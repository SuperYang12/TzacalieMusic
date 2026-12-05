"""Import SimpMusic library and listening data into MongoDB."""

import argparse
from contextlib import closing
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import sqlite3
import sys
import tempfile
import zipfile

from dotenv import dotenv_values
from preferences import portable_settings


DATABASE_FILE = "Music Database"
PREFERENCES_FILE = "settings.preferences_pb"
LIBRARY_COLUMNS = {
    "album": "browseId artistId artistName title tracks liked inLibrary favoriteAt downloadedAt downloadState",
    "artist": "channelId name followed followedAt inLibrary",
    "deleted_lyrics": "videoId provider lyricsId",
    "event_artist": "eventId channelId timestamp",
    "local_playlist": "id title inLibrary downloadedAt downloadState youtubePlaylistId youtube_sync_state tracks syncId",
    "lyrics": "videoId error lines syncType",
    "pair_song_local_playlist": "id playlistId songId position inPlaylist",
    "playback_event": "eventId timestamp videoId albumBrowseId durationSecond listenedSecond syncId deviceId",
    "playlist": "id author description duration durationSeconds privacy title trackCount tracks year liked inLibrary favoriteAt downloadedAt downloadState",
    "podcast_episode_table": "videoId podcastId title authorName authorId description createdDay durationString",
    "podcast_table": "podcastId title authorName authorId description isFavorite inLibrary favoriteTime listEpisodes",
    "search_history": "query",
    "song": "videoId albumId albumName artistId artistName title duration durationSeconds liked likeStatus totalPlayTime inLibrary favoriteAt downloadedAt downloadState",
    "translated_lyrics": "videoId language error lines syncType",
}


def desktop_snapshot(profile, destination):
    database = profile / "db" / DATABASE_FILE
    if not database.is_file():
        raise ValueError("The desktop profile must contain its Room database.")
    with closing(sqlite3.connect(database.as_uri() + "?mode=ro", uri=True)) as source:
        with closing(sqlite3.connect(destination)) as output:
            source.backup(output)


def extract_database(archive, target):
    with zipfile.ZipFile(archive) as backup:
        if backup.namelist().count(DATABASE_FILE) != 1:
            raise ValueError("The ZIP must contain one SimpMusic Room database.")
        with backup.open(DATABASE_FILE) as source, target.open("xb") as destination:
            shutil.copyfileobj(source, destination)
        if PREFERENCES_FILE in backup.namelist():
            return portable_settings(backup.read(PREFERENCES_FILE))
    return {}


def quoted(identifier):
    return '"' + identifier.replace('"', '""') + '"'


def inventory(database):
    if [row[0] for row in database.execute("PRAGMA integrity_check")] != ["ok"]:
        raise ValueError("SQLite integrity check failed.")
    schema_version = database.execute("PRAGMA user_version").fetchone()[0]
    tables = [
        row[0] for row in database.execute(
            "SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY name"
        ) if not row[0].startswith(("room_", "sqlite_", "android_"))
    ]
    if not {"song", "playlist"}.issubset(tables):
        raise ValueError("The SQLite file is missing SimpMusic tables.")
    counts = {
        table: database.execute(f"SELECT count(*) FROM {quoted(table)}").fetchone()[0]
        for table in tables
    }
    return schema_version, counts


def selected_rows(database, table, allowed):
    available = {row[1] for row in database.execute("SELECT * FROM pragma_table_info(?)", (table,))}
    columns = [quoted(column) for column in allowed.split() if column in available]
    if not columns:
        return
    selection = ", ".join(columns)
    for row in database.execute(f"SELECT {selection} FROM {quoted(table)} ORDER BY {selection}"):
        yield dict(row)


def selected_records(database, counts):
    database.row_factory = sqlite3.Row
    for table, allowed in sorted(LIBRARY_COLUMNS.items()):
        if table in counts:
            for index, row in enumerate(selected_rows(database, table, allowed)):
                yield table, index, row


def upload(mongo, database, schema_version, counts, source):
    from pymongo import ReplaceOne

    digest = hashlib.sha256()
    selected_counts = dict.fromkeys(LIBRARY_COLUMNS.keys() & counts.keys(), 0)
    for table, _, row in selected_records(database, counts):
        digest.update(json.dumps([table, row], sort_keys=True).encode())
        digest.update(b"\n")
        selected_counts[table] += 1
    manifest_id = f"{source}:{digest.hexdigest()}"
    manifests = mongo["migration_snapshots"]
    if manifests.find_one({"_id": manifest_id}, {"_id": 1}):
        print(f"Snapshot already imported: {manifest_id}")
        return

    # Deterministic identifiers let a retry overwrite the same rows after a partial import.
    for table, expected in sorted(selected_counts.items()):
        collection = mongo["migration_" + table]
        collection.create_index("snapshot")
        batch = []
        for index, row in enumerate(selected_rows(database, table, LIBRARY_COLUMNS[table])):
            identity = f"{manifest_id}:{index}"
            batch.append(ReplaceOne(
                {"_id": identity}, {"_id": identity, "snapshot": manifest_id, "data": row}, upsert=True
            ))
            if len(batch) == 128:
                collection.bulk_write(batch, ordered=False)
                batch.clear()
        if batch:
            collection.bulk_write(batch, ordered=False)
        if collection.count_documents({"snapshot": manifest_id}) != expected:
            raise ValueError(f"Imported row count did not match for {table}.")

    manifests.update_one(
        {"_id": manifest_id},
        {"$setOnInsert": {
            "source": source, "importedAt": datetime.now(timezone.utc),
            "schemaVersion": schema_version, "tableCounts": selected_counts,
        }},
        upsert=True,
    )
    print(f"Verified MongoDB snapshot: {manifest_id}")
    for table, count in sorted(selected_counts.items()):
        if count:
            print(f"{table}: {count}")


def upload_settings(mongo, source, settings):
    if not settings:
        return
    fingerprint = hashlib.sha256(json.dumps(settings, sort_keys=True).encode()).hexdigest()
    snapshot = f"{source}:{fingerprint}"
    preferences = mongo["migration_preferences"]
    preferences.update_one(
        {"_id": snapshot},
        {"$setOnInsert": {"source": source, "importedAt": datetime.now(timezone.utc), "data": settings}},
        upsert=True,
    )
    saved = preferences.find_one({"_id": snapshot}, {"data": 1})
    if saved is None or saved["data"] != settings:
        raise ValueError("Imported preferences did not match.")
    print(f"Verified listening preferences: {len(settings)}")


def parse_arguments():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--env", type=Path, default=Path(__file__).resolve().parents[2] / ".env")
    commands = parser.add_subparsers(dest="platform", required=True)
    for platform in ("desktop", "android"):
        command = commands.add_parser(platform)
        command.add_argument("source", type=Path)
        command.add_argument("--dry-run", action="store_true")
    return parser.parse_args()


def main():
    args = parse_arguments()
    with tempfile.TemporaryDirectory(prefix="simpmusic-migration-") as directory:
        snapshot = Path(directory) / "import.sqlite"
        if args.platform == "desktop":
            profile = args.source.resolve()
            desktop_snapshot(profile, snapshot)
            preferences = profile / PREFERENCES_FILE
            settings = portable_settings(preferences.read_bytes()) if preferences.is_file() else {}
        else:
            settings = extract_database(args.source.resolve(), snapshot)
        with closing(sqlite3.connect(snapshot.as_uri() + "?mode=ro", uri=True)) as database:
            schema_version, counts = inventory(database)
            print(f"SQLite schema {schema_version}, {len(counts)} application tables")
            if args.dry_run:
                for table, count in counts.items():
                    print(f"{table}: {count}")
                print(f"Portable listening preferences: {len(settings)}")
                return

            config = {**dotenv_values(args.env, interpolate=False), **os.environ}
            if not config.get("MONGODB_URI"):
                raise ValueError("Set MONGODB_URI in .env before importing.")
            name = config.get("MONGODB_DATABASE", "")
            if not re.fullmatch(r"[a-zA-Z0-9_-]{1,63}", name):
                raise ValueError("Set a valid MONGODB_DATABASE in .env.")
            from pymongo import MongoClient

            with MongoClient(config["MONGODB_URI"], serverSelectionTimeoutMS=10000, w="majority") as client:
                upload(client[name], database, schema_version, counts, args.platform)
                upload_settings(client[name], args.platform, settings)


if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        # Driver messages can contain URI credentials or personal data from a failed write.
        message = str(error) if type(error) is ValueError else f"Migration failed ({type(error).__name__})."
        print(message, file=sys.stderr)
        sys.exit(1)
