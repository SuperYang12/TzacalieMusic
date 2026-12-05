import json
from pathlib import Path


_PATH = (
    Path(__file__).resolve().parents[2]
    / "composeApp/src/commonMain/composeResources/files/mongo_sync_schema.json"
)
_SCHEMA = json.loads(_PATH.read_text(encoding="utf-8"))
LIBRARY_COLUMNS = _SCHEMA["tables"]
PORTABLE_KEYS = frozenset(_SCHEMA["settings"])
SHARED_TABLES = _SCHEMA["shared"]
