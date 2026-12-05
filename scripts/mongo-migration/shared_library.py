"""Merge changes from one installation into the shared MongoDB library."""

import gzip
import hashlib
import json
from uuid import UUID

from bson import ObjectId
from fastapi import HTTPException
from gridfs import GridFSBucket
from pymongo.errors import DuplicateKeyError

from schema import PORTABLE_KEYS, SHARED_TABLES


CHILD_FIELDS = {"local_playlist": "entries", "playback_event": "artists"}
PREFERENCE_TYPES = {"boolean", "int", "long", "float", "double", "text", "set"}


def key_for(table, value):
    columns = ["name"] if table == "preferences" else SHARED_TABLES[table]["key"]
    return json.dumps([value.get(column) for column in columns], ensure_ascii=False, separators=(",", ":"))


def validate_item(table, value, key):
    if not isinstance(value, dict) or key_for(table, value) != key:
        raise HTTPException(422, "Invalid item identity")
    if table == "preferences":
        name, kind, item = value.get("name"), value.get("kind"), value.get("value")
        if set(value) != {"name", "kind", "value"} or name not in PORTABLE_KEYS or kind not in PREFERENCE_TYPES:
            raise HTTPException(422, "Invalid preference")
        types = {"boolean": bool, "int": int, "long": int, "float": (int, float), "double": (int, float), "text": str}
        valid = isinstance(item, list) and all(type(entry) is str for entry in item) if kind == "set" else (
            type(item) is not bool and isinstance(item, types[kind]) if kind != "boolean" else type(item) is bool
        )
        if not valid:
            raise HTTPException(422, "Invalid preference value")
        return
    fields = set(SHARED_TABLES[table]["columns"])
    child = CHILD_FIELDS.get(table)
    if set(value) != fields | ({child} if child else set()):
        raise HTTPException(422, "Invalid row fields")
    if any(value[field] is not None and type(value[field]) not in (str, int, float) for field in fields):
        raise HTTPException(422, "Invalid row value")
    if any(value[column] is None for column in SHARED_TABLES[table]["key"]):
        raise HTTPException(422, "Missing row key")
    if child == "entries":
        entries = value[child]
        if not isinstance(entries, list) or any(
            not isinstance(entry, dict) or set(entry) != {"songId", "inPlaylist"}
            or type(entry["songId"]) is not str or type(entry["inPlaylist"]) is not int
            for entry in entries
        ):
            raise HTTPException(422, "Invalid playlist entries")
    if child == "artists" and (
        not isinstance(value[child], list) or any(type(artist) is not str for artist in value[child])
    ):
        raise HTTPException(422, "Invalid artist credits")


def validate_request(payload):
    if not isinstance(payload, dict) or set(payload) != {"device", "revision", "changes"}:
        raise HTTPException(422, "Invalid exchange")
    try:
        device = str(UUID(payload["device"]))
    except (ValueError, TypeError, AttributeError):
        raise HTTPException(422, "Invalid device") from None
    revision, changes = payload["revision"], payload["changes"]
    if revision is not None and (not isinstance(revision, str) or not ObjectId.is_valid(revision)):
        raise HTTPException(422, "Invalid revision")
    if not isinstance(changes, dict) or set(changes) - (SHARED_TABLES.keys() | {"preferences"}):
        raise HTTPException(422, "Invalid table")
    for table, rows in changes.items():
        if not isinstance(rows, dict):
            raise HTTPException(422, "Invalid changes")
        for key, change in rows.items():
            if not isinstance(change, dict) or set(change) != {"before", "after"}:
                raise HTTPException(422, "Invalid change")
            for value in (change["before"], change["after"]):
                if value is not None:
                    validate_item(table, value, key)
    return device, revision, changes


def merge_tracks(before, incoming, current):
    # Keep concurrent additions and honour removals of entries that both devices had seen.
    # Use the submitting device's order for the entries it edited.
    def item_id(entry):
        return entry["songId"], entry["inPlaylist"]

    old = set(map(item_id, before))
    incoming_ids = set(map(item_id, incoming))
    current_ids = set(map(item_id, current))
    retained = [entry for entry in incoming if item_id(entry) in current_ids or item_id(entry) not in old]
    return retained + [entry for entry in current if item_id(entry) not in incoming_ids | old]


def merge_item(table, before, after, current):
    if current == before or current == after:
        return after
    if after is None or current is None:
        return current
    if table == "preferences":
        return after if before is not None else current
    result = dict(current)
    for key, value in after.items():
        if before is not None and value != before[key]:
            result[key] = value
        elif before is None and (result.get(key) is None or key in {"liked", "followed", "isFavorite"} and value):
            result[key] = value
    if table == "local_playlist" and current["entries"] != after["entries"]:
        old = before["entries"] if before is not None else []
        if old != after["entries"]:
            result["entries"] = merge_tracks(old, after["entries"], current["entries"])
    if table == "playback_event":
        result["artists"] = sorted(set(current["artists"]) | set(after["artists"]))
    return result


def exchange(mongo, scope, payload):
    device, revision, changes = validate_request(payload)
    receipt = hashlib.sha256(json.dumps(payload, sort_keys=True, ensure_ascii=False).encode()).hexdigest()
    pointers = mongo["shared_library_versions"]
    bucket = GridFSBucket(mongo, bucket_name="shared_library")
    for _ in range(8):
        pointer = pointers.find_one({"_id": scope})
        identity = pointer["revision"] if pointer else None
        if not changes and revision == (str(identity) if identity else None):
            return {"revision": revision, "tables": None}
        if identity:
            with bucket.open_download_stream(identity) as stream:
                tables = json.loads(gzip.decompress(stream.read()))
        else:
            tables = {}
        if pointer and pointer.get("receipts", {}).get(device) == receipt:
            return {"revision": str(identity) if identity else None, "tables": tables}
        dirty = False
        for table, records in changes.items():
            rows = tables.setdefault(table, {})
            for key, change in records.items():
                current = rows.get(key)
                merged = merge_item(table, change["before"], change["after"], current)
                if merged != current:
                    dirty = True
                    if merged is None:
                        rows.pop(key, None)
                    else:
                        rows[key] = merged
        if not changes:
            return {"revision": str(identity) if identity else None, "tables": tables}

        updated = bucket.upload_from_stream("library.json.gz", gzip.compress(
            json.dumps(tables, ensure_ascii=False, separators=(",", ":")).encode(), compresslevel=3
        )) if dirty else identity
        try:
            result = pointers.update_one(
                {"_id": scope, "revision": identity},
                {"$set": {"revision": updated, f"receipts.{device}": receipt}},
                upsert=not pointer,
            )
            accepted = result.matched_count or result.upserted_id is not None
        except DuplicateKeyError:
            accepted = False
        if accepted:
            return {"revision": str(updated) if updated else None, "tables": tables}
        if dirty:
            bucket.delete(updated)
    raise HTTPException(503, "Concurrent library update")
