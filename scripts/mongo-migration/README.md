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

## Send backups from Android and desktop

The clients share the table and preference schema with the server. They keep
working against their local database and retry a changed snapshot every minute
while the app is open. The server verifies the private API token and keeps
each installation's snapshot independently. An authenticated GET to
`/v1/library/{device}` retrieves that installation's latest snapshot as JSON.

The clients also exchange library changes through the authenticated
`POST /v2/library` endpoint. Each installation remembers its last applied
state in Room and DataStore, so edits made offline can be submitted after
reconnection. Android and desktop pull and apply changes while open, on the
same timer as the device backups. The shared library uses the app's sync
IDs for plays and local playlists. Field edits from different devices can
merge, and concurrent playlist additions are kept. For the same field,
the last change received by the service wins after the initial merge.
The first exchange combines existing data without issuing deletion requests.
The shared rows exclude sign-ins, download state and audio files.

On the VPS, retain the repository layout and put `MONGODB_URI`,
`MONGODB_DATABASE` and `MONGO_SYNC_TOKEN` in the root `.env`. Start the service
bound to loopback and route HTTPS to it using the VPS reverse proxy. The
proxy request size limit should allow snapshots up to 64 MiB.

```bash
python -m pip install -r scripts/mongo-migration/service-requirements.txt
python -m uvicorn --app-dir scripts/mongo-migration sync_service:app --host 127.0.0.1 --port 8012
```

For systemd, use the supplied unit with the service installed at
`/opt/tzacalie-music-sync` and its Python environment at `.venv`. Keep the
three service variables in `/etc/tzacalie-music-sync.env` with mode `0600`.
The local SSH credentials in `.env` are used for deployment only.

The supplied Nginx site uses a dedicated TLS port 8443 with a Let's Encrypt
IP certificate. For this layout, install Certbot 5.4 or newer in `.acme`,
serve the ACME challenge from `/var/www/tzacalie-acme` on port 80 for the VPS
IP, and issue the certificate with the `shortlived` profile and cert name
`tzacalie-music-ip`. Enable the supplied ACME timer so Nginx reloads after
successful renewal.

In the local root `.env`, set `MONGO_SYNC_URL` to the service's HTTPS base URL.
Use the same `MONGO_SYNC_TOKEN` when building the private Android and desktop
packages. These packages contain the API token and should be shared only
with people who may access the backups. The MongoDB URI stays on the server
and in the local migration environment.
