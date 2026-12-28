# mongo-restore-check

Automatically restore your MongoDB backups in a throwaway Docker container and verify they actually work.

[![License](https://img.shields.io/badge/license-Apache--2.0-blue.svg)](LICENSE)

> Untested backups are just hopes.

A backup job that exits with code 0 proves very little: the file may be truncated, stale, impossible to restore on the
MongoDB version you run, or restorable but missing last week's data. `mongo-restore-check` restores the backup into a
fresh MongoDB container, runs checks, and tells you the result (exit code, HTML/JSON report, metrics, alerts), so you
find out today instead of during the outage. It is the MongoDB sibling of
[pg-restore-check](https://github.com/coderion/pg-restore-check).

## Why not your own cron script?

`mongorestore` into a scratch server from cron is a good start. The work is in everything around that line:

* a fresh MongoDB container for every run, in the versions you choose, removed afterwards also when the run fails,
* picking the newest backup from a directory, SFTP, S3/MinIO or HTTP(S), checking its age and SHA-256 and decrypting
  [age](docs/configuration.md#encrypted-backups-sourcedecryption) files,
* checking the data, not only the exit code: the restored document counts against the backup itself, drops since the
  previous run, freshness, your own queries, expected indexes, `validate`,
* telling you about it: exit code, HTML/JSON reports, Prometheus metrics, alerts by Google Chat, Slack, e-mail or
  webhook, and a web UI with the history.

## Quick start

Check that **one backup file in the current directory** restores. You need Docker (running). Until an image is
published, build it from the repository:

```bash
docker build -t coderion/mongo-restore-check .
```

*Linux / WSL*

```bash
docker run --rm \
  -v /var/run/docker.sock:/var/run/docker.sock \
  -v "$PWD:/backups:ro" \
  -v "$PWD/reports:/reports" \
  -e MONGO_RESTORE_CHECK_SOURCE_PATTERN=mydb.archive.gz \
  -e MONGO_RESTORE_CHECK_TARGETS_0_IMAGE=mongo:8.0 \
  coderion/mongo-restore-check
```

*Windows (PowerShell)*

```powershell
docker run --rm `
  -v /var/run/docker.sock:/var/run/docker.sock `
  -v "${PWD}:/backups:ro" `
  -v "${PWD}/reports:/reports" `
  -e MONGO_RESTORE_CHECK_SOURCE_PATTERN=mydb.archive.gz `
  -e MONGO_RESTORE_CHECK_TARGETS_0_IMAGE=mongo:8.0 `
  coderion/mongo-restore-check
```

Replace the file name, and `mongo:8.0` with the version you run in production. Without
`MONGO_RESTORE_CHECK_SOURCE_PATTERN` the newest file in the folder is checked, whatever it is.

* The last log line says `finished with status OK` (or `FAILED`).
* Exit code: `0` = OK, `1` = the backup does not restore or a check failed, `2` = configuration or environment error.
* `reports/latest.html` shows status, restore time, checks and all collections with document counts.

Supported backups: `mongodump --archive` (with or without `--gzip`) and the `mongodump --out` directory packed with tar.
Details in [Configuration](docs/configuration.md#supported-backups).

## Next steps

| I want to... | Read |
|---|---|
| use a config file, check data, restore into several MongoDB versions | [docs/configuration.md](docs/configuration.md) |
| fetch the backup from SFTP, S3/MinIO or HTTP(S) | [docs/examples.md](docs/examples.md) |
| run it on a schedule, with Prometheus metrics and alerts | [docs/examples.md](docs/examples.md#running-continuously-scheduled-mode), [docs/reporting.md](docs/reporting.md) |

## How it works

1. **Select** the newest backup from the configured source and download it to an owner-only temporary file.
2. **Verify** SHA-256 (if configured) and age.
3. **Read** the whole backup: detect the format and server version, find truncation or damage, count the documents.
   An interrupted `mongodump` can still leave a well-formed file with only part of the data, so check the exit code of
   your backup job and set `min-documents` or `max-drop-percent` for the important collections.
4. For every target: start `mongo:<tag>` **without any network** (by default) with authentication and a random
   password, copy the backup into it, run `mongorestore` inside the container and measure the time.
5. Run the **checks** through `docker exec`, starting with a comparison of the restored data with the backup.
6. Remove container, volumes and temporary files, write the **report**, update **metrics** and send a
   **notification**.

## Security warning

The tool starts containers through the Docker API. Mounting `/var/run/docker.sock` gives the process **root-equivalent
control of the host**. Run it on a dedicated host or VM and never expose the metrics port publicly. Secrets are passed
as environment variables and never logged. See [SECURITY.md](SECURITY.md).

## Known limitations

* The Docker daemon must be reachable; Windows containers are not supported.
* Downloaded backups need free disk space equal to their size, and the container needs space for the copy and the
  restored database (a tar is also unpacked there).
* The backup is read once before the restore, and counts are exact `countDocuments`; both take time on large data.
* Only logical `mongodump` backups: no file system snapshots, sharded cluster backups or Atlas/Ops Manager repositories.
* Users and roles are not verified.
* Health of the source database is not checked, only that the backup restores and looks right.

## Development

```bash
mvn test      # unit tests
mvn verify    # + integration tests with real MongoDB and MinIO containers (needs Docker)
```

See [CONTRIBUTING.md](CONTRIBUTING.md) and [SECURITY.md](SECURITY.md). Licensed under the
[Apache License 2.0](LICENSE).
