# mongo-restore-check

Automatically restore your MongoDB backups in a throwaway Docker container and verify they actually work.

[![build](https://github.com/coderion/mongo-restore-check/actions/workflows/build.yml/badge.svg?branch=master)](https://github.com/coderion/mongo-restore-check/actions/workflows/build.yml)
[![Docker image version](https://img.shields.io/docker/v/coderion/mongo-restore-check?sort=semver&label=version)](https://hub.docker.com/r/coderion/mongo-restore-check/tags)
[![Docker pulls](https://img.shields.io/docker/pulls/coderion/mongo-restore-check)](https://hub.docker.com/r/coderion/mongo-restore-check)
[![License](https://img.shields.io/badge/license-Apache--2.0-blue.svg)](LICENSE)

> Untested backups are just hopes.

Looking for a similar tool for PostgreSQL? See [pg-restore-check](https://github.com/coderion/pg-restore-check).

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

Check that **one backup file in the current directory** restores. You need Docker (running) and nothing else.

**1. Go to the folder with your backup and run the check.** The image
[`coderion/mongo-restore-check`](https://hub.docker.com/r/coderion/mongo-restore-check) is pulled from Docker Hub on
the first run. Replace `mydb.archive.gz` with the file name and `mongo:8.0` with the MongoDB version you run in
production.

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

Without `MONGO_RESTORE_CHECK_SOURCE_PATTERN` the newest file in the folder is checked, **whatever it is**: leave it out
only when the folder holds nothing but backups (a newer `.sha256` or notes file would be restored, and fail).

Docker keeps using an image it already has, so update it with `docker pull coderion/mongo-restore-check`.

**2. Read the result.**

* The last log line says `finished with status OK` (or `FAILED`).
* The exit code is the result: `0` = OK, `1` = the run failed (the backup does not restore, a check failed, or a target
  could not be started, for example because of a mistyped image tag), `2` = configuration or environment error (for
  example the tool cannot reach Docker). Show it with `echo $?` (Linux) or `$LASTEXITCODE` (PowerShell). If `docker run`
  itself fails, the code is Docker's own.
* Open `reports/latest.html` in a browser: status, restore time, checks and all collections with document counts. The
  same data for scripts is in `reports/latest.json`.

Good to know:

* The first run downloads the `mongo` image, which can take a few minutes.
* Your backup is mounted read-only and never modified. The MongoDB container and all temporary files are removed
  afterwards, also after a failure.
* Supported backups: `mongodump --archive` (with or without `--gzip`) and the `mongodump --out` directory packed with
  tar. Details in [Configuration](docs/configuration.md#supported-backups).
* With nothing else configured the check proves that the backup file is readable to the end, restores, and that the
  restored collections match it (document counts; only their existence for `--oplog` backups). It cannot tell that an
  interrupted `mongodump` saved only part of the data. To check that the backup contains the right data (expected
  document counts, freshness, your own queries), see
  [Configuration](docs/configuration.md#checks-what-must-be-true-after-the-restore).
* On Linux the files in `reports/` belong to root (the container's user).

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
