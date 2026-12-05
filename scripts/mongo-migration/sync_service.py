"""VPS API for saving Android and desktop library snapshots in MongoDB."""

from contextlib import asynccontextmanager
from datetime import datetime, timezone
import hashlib
import hmac
import json
import os
from pathlib import Path
import re
from typing import Annotated
from uuid import UUID

from bson import BSON
from bson.errors import InvalidDocument
from dotenv import dotenv_values
from fastapi import Depends, FastAPI, HTTPException, Request, Response
from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer
from pymongo import MongoClient, ReplaceOne
from pymongo.errors import PyMongoError
from starlette.concurrency import run_in_threadpool

from schema import LIBRARY_COLUMNS, PORTABLE_KEYS
from shared_library import exchange


MAX_BODY = 64 * 1024 * 1024
MAX_ROW = 2 * 1024 * 1024


@asynccontextmanager
async def lifespan(app):
    env_file = Path(__file__).resolve().parents[2] / ".env"
    env = {**dotenv_values(env_file, interpolate=False), **os.environ}
    token = env.get("MONGO_SYNC_TOKEN") or ""
    uri = env.get("MONGODB_URI") or ""
    name = env.get("MONGODB_DATABASE") or ""
    if not re.fullmatch(r"[a-zA-Z0-9_-]{32,128}", token) or not uri or not name:
        raise RuntimeError("Set MONGODB_URI, MONGODB_DATABASE and MONGO_SYNC_TOKEN.")
    with MongoClient(uri, serverSelectionTimeoutMS=10000, w="majority") as client:
        app.state.token = token
        app.state.database = client[name]
        yield


app = FastAPI(lifespan=lifespan, docs_url=None, redoc_url=None, openapi_url=None)
bearer = HTTPBearer(auto_error=False)


def authenticate(request: Request, credentials: Annotated[HTTPAuthorizationCredentials | None, Depends(bearer)]):
    given = credentials.credentials.encode() if credentials else b""
    if not hmac.compare_digest(given, request.app.state.token.encode()):
        raise HTTPException(401, headers={"WWW-Authenticate": "Bearer"})


def primitive(value):
    return value is None or type(value) in (str, bool, int, float)


def valid_preference(value):
    return primitive(value) or isinstance(value, list) and all(isinstance(item, str) for item in value)


def validate(payload):
    if not isinstance(payload, dict) or set(payload) != {"tables", "settings"}:
        raise HTTPException(422, "Invalid snapshot")
    tables, settings = payload["tables"], payload["settings"]
    if not isinstance(tables, dict) or set(tables) != set(LIBRARY_COLUMNS):
        raise HTTPException(422, "Invalid tables")
    if not isinstance(settings, dict) or set(settings) - PORTABLE_KEYS:
        raise HTTPException(422, "Invalid settings")
    if not all(valid_preference(value) for value in settings.values()):
        raise HTTPException(422, "Invalid settings")

    for table, rows in tables.items():
        if not isinstance(rows, list):
            raise HTTPException(422, "Invalid rows")
        allowed = set(LIBRARY_COLUMNS[table])
        for row in rows:
            if not isinstance(row, dict) or not row or set(row) - allowed or not all(map(primitive, row.values())):
                raise HTTPException(422, "Invalid row")
            try:
                encoded = BSON.encode(row)
            except (ValueError, OverflowError, InvalidDocument):
                raise HTTPException(422, "Invalid row") from None
            if len(encoded) > MAX_ROW:
                raise HTTPException(413, "Row too large")
    try:
        settings_size = len(BSON.encode(settings))
    except (ValueError, OverflowError, InvalidDocument):
        raise HTTPException(422, "Invalid settings") from None
    if settings_size > MAX_ROW:
        raise HTTPException(413, "Settings too large")
    return tables, settings


def save_snapshot(mongo, device, body):
    snapshot = hashlib.sha256(body).hexdigest()
    try:
        payload = json.loads(body)
    except (ValueError, RecursionError):
        raise HTTPException(422, "Invalid JSON") from None
    tables, settings = validate(payload)
    identity = f"{device}:{snapshot}"
    manifests = mongo["sync_snapshots"]
    if manifests.find_one({"_id": identity}, {"_id": 1}) is None:
        for table, rows in tables.items():
            collection = mongo["sync_" + table]
            collection.create_index([("snapshot", 1), ("position", 1)])
            for start in range(0, len(rows), 128):
                batch = []
                for index, row in enumerate(rows[start:start + 128], start=start):
                    key = f"{identity}:{index}"
                    batch.append(ReplaceOne(
                        {"_id": key},
                        {"_id": key, "snapshot": identity, "position": index, "data": row},
                        upsert=True,
                    ))
                collection.bulk_write(batch, ordered=False)
        manifests.update_one(
            {"_id": identity},
            {"$setOnInsert": {
                "device": device, "receivedAt": datetime.now(timezone.utc), "settings": settings,
                "tableCounts": {table: len(rows) for table, rows in tables.items()},
            }},
            upsert=True,
        )
    mongo["sync_devices"].update_one(
        {"_id": device}, {"$set": {"snapshot": identity, "lastSeenAt": datetime.now(timezone.utc)}},
        upsert=True,
    )


@app.put("/v1/library/{device}", dependencies=[Depends(authenticate)], status_code=204)
async def push(device: UUID, request: Request):
    body = bytearray()
    async for chunk in request.stream():
        if len(body) + len(chunk) > MAX_BODY:
            raise HTTPException(413, "Snapshot too large")
        body.extend(chunk)
    try:
        await run_in_threadpool(save_snapshot, request.app.state.database, str(device), body)
    except PyMongoError:
        raise HTTPException(503, "Storage unavailable") from None
    return Response(status_code=204)


@app.get("/v1/library/{device}", dependencies=[Depends(authenticate)])
def pull(device: UUID, request: Request):
    mongo = request.app.state.database
    try:
        profile = mongo["sync_devices"].find_one({"_id": str(device)}, {"snapshot": 1})
        if profile is None:
            raise HTTPException(404, "Device snapshot not found")
        identity = profile["snapshot"]
        manifest = mongo["sync_snapshots"].find_one({"_id": identity}, {"settings": 1, "tableCounts": 1})
        tables = {}
        for table in manifest["tableCounts"]:
            cursor = mongo["sync_" + table].find({"snapshot": identity}, {"_id": 0, "data": 1})
            tables[table] = [row["data"] for row in cursor.sort("position", 1)]
        return {"tables": tables, "settings": manifest["settings"]}
    except PyMongoError:
        raise HTTPException(503, "Storage unavailable") from None


@app.post("/v2/library", dependencies=[Depends(authenticate)])
async def synchronize(request: Request):
    body = bytearray()
    async for chunk in request.stream():
        if len(body) + len(chunk) > MAX_BODY:
            raise HTTPException(413, "Updates too large")
        body.extend(chunk)
    try:
        payload = json.loads(body)
    except (ValueError, RecursionError):
        raise HTTPException(422, "Invalid exchange JSON") from None
    try:
        return await run_in_threadpool(exchange, request.app.state.database, "personal", payload)
    except PyMongoError:
        raise HTTPException(503, "Storage unavailable") from None
