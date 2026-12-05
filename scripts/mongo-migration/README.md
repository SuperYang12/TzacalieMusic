# Import an existing SimpMusic library into MongoDB

Copy `.env.example` to `.env` in the repository root and set `MONGODB_URI`
and `MONGODB_DATABASE`. Install the dependencies with Python 3.10 or later.

```powershell
python -m pip install -r scripts/mongo-migration/requirements.txt
python scripts/mongo-migration/migrate.py desktop "$env:USERPROFILE/.simpmusic" --dry-run
python scripts/mongo-migration/migrate.py desktop "$env:USERPROFILE/.simpmusic"
python scripts/mongo-migration/migrate.py android "C:/path/to/SimpMusic-backup.zip"
```

The desktop import uses the SQLite backup API so it captures committed writes
from the WAL. The Android import reads the database entry in an existing
SimpMusic backup ZIP. Both validate SQLite integrity before opening MongoDB.

The importer uploads selected library and listening data, plus portable
preferences in `migration_preferences`. It leaves account credentials,
device-specific settings, download files and the original profile in place.
The dry run prints the local table inventory and preference count. MongoDB stores imported
rows in `migration_<table>` collections. Use the snapshot ID from
`migration_snapshots` as the filter on the `snapshot` field. The manifest appears
after row counts have been verified. Repeating an unchanged import from the same
platform reuses the same snapshot.
