# Configuration

Back to the [README](../README.md) · [Examples](examples.md) · [Reports and metrics](reporting.md)

The tool is configured with one YAML file, with environment variables, or with both (environment variables win).
A complete, commented example is [examples/application-example.yml](../examples/application-example.yml).

* [The file at a glance](#the-file-at-a-glance)
* [How to pass the configuration](#how-to-pass-the-configuration)
* [Top-level options](#top-level-options)
* [`source`: where the backup comes from](#source-where-the-backup-comes-from)
* [`targets`: which MongoDB versions to restore into](#targets-which-mongodb-versions-to-restore-into)
* [`checks`: what must be true after the restore](#checks-what-must-be-true-after-the-restore)
* [`notify`](#notify)
* [`metrics`](#metrics)
* [`docker`](#docker)

## The file at a glance

Everything lives under one `mongo-restore-check:` key. Only `targets` is required when the backups are local files in
`/backups`.

```yaml
mongo-restore-check:
  # --- how the tool runs -------------------------------------------------------------
  mode: run-once                # run-once (default): check once and exit | scheduled: keep running
  schedule: "0 0 3 * * *"       # scheduled mode only: Spring cron (6 fields), here every day at 03:00
  report-dir: ./reports         # where reports are written
  # keep-reports: 100            # delete older reports; 0 (default) keeps everything
  # allow-empty: true            # accept a backup without collections; by default it fails

  # --- where the backup comes from ------------------------------------------------------
  source:
    type: local                 # local | sftp | s3 | http
    path: /var/backups/mongodb  #   ...the options depend on the type, see below
    pattern: "*.archive.gz"
    max-age: 26h                # fail when the newest backup is older than this
    checksum-suffix: .sha256    # fail when the SHA-256 in <backup>.sha256 does not match

  # --- MongoDB versions to restore into (required, at least one) ---------------------------
  targets:
    - name: production
      image: mongo:8.0
    - name: upgrade-candidate   # several targets = one restore per version, one result each
      image: mongo:8.2

  # --- what must be true after the restore (optional) ---------------------------------------
  checks:
    - collection: clinic.patients
      min-documents: 1000
    - validate: true

  # --- alerts (optional) --------------------------------------------------------------
  notify:
    google-chat-webhook-env: GCHAT_WEBHOOK

  # --- metrics (optional) -------------------------------------------------------------
  metrics:
    collection-documents: [clinic.patients, clinic.visits]
```

Without any `checks` the run still proves that the backup file is readable to the end and **restores**, and that every
collection stored in it exists afterwards with the same number of documents (with an oplog only existence is checked).
The age of the backup is checked only when `source.max-age` is set. Checks add "and it contains what it should".

Durations are written `30s`, `15m`, `26h`, `7d`; sizes `500MB`, `20GB`.

## How to pass the configuration

**A file.** Point Spring at it:

```bash
java -jar mongo-restore-check.jar --spring.config.additional-location=file:./my-config.yml
```

In Docker mount the file and set `SPRING_CONFIG_ADDITIONAL_LOCATION=file:/config/application.yml`. The value must
point to a **file** (or a directory that contains `application.yml`); a directory holding only
`application-example.yml` is not loaded.

**Environment variables.** Every option can be set without a file: prefix `MONGO_RESTORE_CHECK_`, upper case, `.` and `-`
become `_`, list items get an index:

| In the file | As an environment variable |
|---|---|
| `mode: scheduled` | `MONGO_RESTORE_CHECK_MODE=scheduled` |
| `source.type: local` | `MONGO_RESTORE_CHECK_SOURCE_TYPE=local` |
| `source.max-age: 26h` | `MONGO_RESTORE_CHECK_SOURCE_MAX_AGE=26h` |
| `targets[0].image: mongo:8.0` | `MONGO_RESTORE_CHECK_TARGETS_0_IMAGE=mongo:8.0` |
| `checks[0].validate: true` | `MONGO_RESTORE_CHECK_CHECKS_0_VALIDATE=true` |

**Secrets never go into the file.** Options whose name ends in `-from-env` (`password-from-env`,
`value-from-env`, `google-chat-webhook-env`, ...) hold the *name* of an environment variable; the secret itself is read
from that variable at run time and is never logged.

## Top-level options

| Option | Default | Meaning |
|---|---|---|
| `mode` | `run-once` | `run-once` checks once and exits with the result as exit code; `scheduled` keeps running, checks on a cron schedule and serves metrics |
| `schedule` | none | Spring cron expression with 6 fields (`second minute hour day month weekday`); required in `scheduled` mode |
| `schedule-zone` | system zone | time zone of the schedule, e.g. `Europe/Warsaw` |
| `run-on-startup` | `false` | `scheduled` mode: also run once right after start, so you see a result without waiting for the first cron tick (every restart then triggers a full restore) |
| `report-dir` | `./reports` | where reports and `history.json` are written (the Docker image uses `/reports`) |
| `keep-reports` | `0` | keep only this many of the newest reports (JSON and HTML) and delete older ones after every run; `0` keeps everything. `latest.*` and `history.json` are never deleted |
| `allow-empty` | `false` | accept a backup that restores into a database without any collections, or with empty ones only (see [below](#checks-what-must-be-true-after-the-restore)) |

### `web`: history of runs in the browser (scheduled mode)

An optional page with the recent runs, served by the same process that runs the checks. It reads the report
directory (`report-dir`); there is no database. Off by default. See [Reports](reporting.md#web-ui).

| Option | Default | Meaning |
|---|---|---|
| `web.enabled` | `false` | serve `/ui` (list of runs and one page per run) and `/api/runs` (JSON); needs `mode: scheduled` |
| `web.recent-runs` | `50` | how many runs the list shows (1 to 1000) |
| `web.auth.enabled` | `false` | require HTTP Basic authentication for the UI and the API (not for `/actuator`). Off by default |
| `web.auth.username`, `web.auth.password-from-env` | none | required when `web.auth.enabled` is `true`; the variable holds the password. If it is empty the application does not start. Setting them without `web.auth.enabled: true` is rejected, so that a login is never skipped by mistake |

Exit codes in `run-once` mode: `0` = OK, `1` = the backup or a check failed, `2` = configuration or environment error.

## `source`: where the backup comes from

Common to all types:

| Option | Meaning |
|---|---|
| `type` | `local`, `sftp`, `s3` or `http`; may be left out for local files, required when any option of a remote source is set |
| `max-age` | fail when the backup is older than this (`26h`); no limit when unset |
| `checksum` | expected SHA-256 given directly |
| `checksum-suffix` | sidecar file next to the backup, e.g. `.sha256` (`local`, `sftp`, `s3`) |
| `checksum-url` | URL of a file holding the SHA-256 (any type; the way to do it for `http`) |

A checksum file may contain plain hex or `sha256sum` output. A mismatch is a failure and the backup is not restored.
Create the sidecar on the server with `sha256sum db.archive.gz > db.archive.gz.sha256`.

### `local`

The newest file in a directory. The file is used in place, read-only, and never modified or deleted.

| Option | Default | Meaning |
|---|---|---|
| `path` | `/backups` without `type`, else required | directory containing the backups (a network share works too) |
| `pattern` | `*` | file name filter: a glob (`*.archive.gz`, `db-*.archive`), or `regex:<expression>` |

### `sftp`

The newest regular file in a remote directory.

| Option | Default | Meaning |
|---|---|---|
| `host`, `port` | required, `22` | server |
| `username` | required | account (use a dedicated, read-only one) |
| `remote-dir` | required | directory on the server |
| `pattern` | `*` | file name filter, as for `local` |
| `private-key-file-from-env` | | name of the variable holding the **path** of the private key file |
| `private-key-passphrase-from-env` | | name of the variable holding the key's passphrase |
| `password-from-env` | | name of the variable holding the password (instead of, or besides, the key) |
| `known-hosts-file` | required | `known_hosts` file used to verify the server's host key |
| `insecure-skip-host-key-check` | `false` | skip the host key check (a warning is logged; not recommended) |
| `max-size` | `50GB` | refuse larger files |
| `connect-timeout`, `response-timeout`, `download-timeout` | `10s`, `30s`, `2h` | |
| `max-retries` | `3` | retries after network errors (wrong credentials or an untrusted host key are not retried) |

### `s3`

The newest object under a prefix of an S3 or S3-compatible bucket (MinIO, Ceph, ...).

| Option | Default | Meaning |
|---|---|---|
| `bucket` | required | bucket name |
| `prefix` | empty | only objects under this key prefix |
| `pattern` | `*` | file name filter, as for `local` |
| `region` | from the AWS chain | e.g. `eu-central-1` |
| `endpoint` | AWS | URL of an S3-compatible store |
| `path-style-access` | `false` | usually `true` together with `endpoint` |

Credentials come from the standard AWS provider chain: `AWS_ACCESS_KEY_ID` / `AWS_SECRET_ACCESS_KEY`, a profile, or an
instance/task role. Use a read-only key.

### `http`

One URL, downloaded over HTTPS.

| Option | Default | Meaning |
|---|---|---|
| `url` | required | the file; may contain `{date}` (see below). A presigned URL works as it is |
| `auth.header`, `auth.value-from-env` | `Authorization` | header sent with the request; the variable holds the whole value, e.g. `Bearer abc123`. Sent only to the origin of `url`, dropped on redirects elsewhere |
| `date-format`, `date-lookback-days` | `yyyy-MM-dd`, `1` | `{date}` becomes today; if that file does not exist yet, up to this many earlier days are tried |
| `allow-insecure-http` | `false` | allow plain `http://` (not recommended) |
| `max-size` | `50GB` | refuse larger files |
| `connect-timeout`, `response-timeout`, `download-timeout` | `10s`, `30s`, `2h` | |
| `max-retries` | `3` | interrupted downloads resume with a `Range` request |

`{date}` is replaced only in `url`, not in `checksum-url`. Tokens and query strings are never logged.

Downloaded backups (`sftp`, `s3`, `http`) are stored in a private temporary directory (`docker.work-dir`) and deleted
after the run, so that directory needs free space equal to the backup.

### Encrypted backups: `source.decryption`

Backups that were encrypted with [age](https://github.com/FiloSottile/age) before they were stored can be tested with
every source type. The backup is fetched as usual, decrypted into a private temporary directory, restored, and the
decrypted copy is deleted afterwards.

```yaml
mongo-restore-check:
  source:
    type: local
    path: /backups
    pattern: "*.archive.gz.age"
    decryption:
      identity-file-from-env: AGE_IDENTITY_FILE   # the variable holds the PATH of the identity file
```

| Option | Default | Meaning |
|---|---|---|
| `type` | `age` | the encryption tool (only `age` is supported) |
| `identity-file-from-env` | | name of the variable that holds the **path** of the age identity (private key) file |
| `identity-from-env` | | alternative: name of the variable that holds the **key itself** (`AGE-SECRET-KEY-1...`) |
| `command` | `age` | the `age` executable (the Docker image contains it; with the jar it must be in `PATH`) |
| `timeout` | `1h` | give up when decryption takes longer |

Set exactly one of `identity-file-from-env` and `identity-from-env`. The key is never read from the configuration file,
never logged and never part of an error message.

* The checksum (`checksum`, `checksum-suffix`, ...) belongs to the **stored, encrypted** file and is verified before
  decryption. The `sha256` in the report is the one of the decrypted backup.
* A key that does not match, or a file that is not an age file, makes the run `FAILED` with the message from age
  (for example `no identity matched any of the recipients`).
* The decrypted copy lives in `docker.work-dir`, which therefore needs free space equal to the backup.
* Files encrypted with a passphrase (instead of a key) are not supported: they need an interactive prompt.

## `targets`: which MongoDB versions to restore into

Every target is a Docker image that is started for the restore and removed afterwards. Each gets its own result.

```yaml
targets:
  - name: production            # shown in reports and metrics (defaults to the image)
    image: mongo:8.0            # an image with mongod, mongorestore and mongosh, like the official ones
    server-args: ["--wiredTigerCacheSizeGB", "2"]
    startup-timeout: 2m
    restore-timeout: 2h
    jobs: 4                     # parallel collections and insertion workers per collection
    restore-args: ["--maintainInsertionOrder"]
  - name: upgrade-candidate
    image: mongo:8.2
```

Use the MongoDB version you run in production, and a newer one to test an upgrade. The tool reads the server version
from the backup and **warns when it comes from a newer major version than the target**.

`mongorestore` runs inside the target container with `--stopOnError`; a document that cannot be inserted fails the
target. Users and roles (`admin.system.*`) are not restored, except when the dump has an oplog, which `mongorestore`
cannot combine with a namespace filter. The server runs with authentication, a random password and the TTL monitor
switched off, so that expired documents of the backup are still there when they are checked.

With `restore-args` that filter or rename namespaces (`--nsInclude`, `--nsExclude`, `--nsFrom`, ...) the comparison
with the backup is skipped.

### Supported backups

| Backup | Example |
|---|---|
| archive | `mongodump --archive=db.archive` |
| compressed archive (recommended) | `mongodump --archive=db.archive.gz --gzip` |
| dump directory packed with tar | `mongodump --out=dump && tar -czf db.tar.gz dump` |
| dump directory with `.bson.gz` files, packed | `mongodump --gzip --out=dump && tar -cf db.tar dump` |

The format is recognised by the content, not by the name (remember to let `source.pattern` match your files). Add
`--oplog` to `mongodump` of a replica set and the oplog is replayed. A tar holds exactly one dump directory.

Not supported: file system snapshots and copies of `dbPath`, Percona Backup for MongoDB, Atlas and Ops Manager backup
repositories, sharded cluster backups, ZIP and zstd.

## `checks`: what must be true after the restore

`connectivity` always runs first. Three more things are verified without any configuration:

* **The backup is complete.** Before the restore the whole file is read: an archive or tar that was cut off, damaged
  gzip data or a broken BSON document fail the run. This cannot find everything: an interrupted `mongodump` may still close
  the collection it was writing, leaving a well-formed file with only part of the data. Check the exit code of your
  backup job, and use `min-documents` or `max-drop-percent`.
* **`matches-backup`:** every collection stored in the backup exists and has the same number of documents as in the
  backup. Views and time series are not counted. With an oplog only the existence of the collections is checked (those that
  the oplog drops or renames are not expected), not the counts.
* **`contents`:** a backup of the wrong or an empty database restores perfectly, with nothing in it. Without any
  collection the run fails; when all collections are empty there is a warning. Set `allow-empty: true` if expected.

Each entry of the list may enable several checks:

```yaml
checks:
  - collection: clinic.patients      # database.collection
    min-documents: 1000
    max-documents: 5000000
    max-drop-percent: 20             # vs. the previous successful run (history.json in report-dir)
  - collection: clinic.visits
    freshness-field: visitedAt       # a date, or an ObjectId such as _id
    freshness-max-age: 48h
  - name: no cancelled visits with a price
    collection: clinic.visits
    filter: '{"cancelled": true, "price": {"$gt": 0}}'
    expect: "= 0"                    # the number of matching documents
  - collection: clinic.visits
    pipeline: '[{"$group": {"_id": null, "total": {"$sum": "$price"}}}]'
    expect: "> 0"                    # first field other than _id of the first result
  - validate: true                   # run "validate" on every restored collection
    indexes: ["clinic.visits:visits_patient"]
```

| Option | Meaning |
|---|---|
| `collection` | `database.collection` (the database name ends at the first dot) |
| `min-documents`, `max-documents` | allowed document count range |
| `max-drop-percent` | fail when the collection has shrunk by more than this since the last successful run |
| `freshness-field`, `freshness-max-age` | the newest value of the field must be younger than the age |
| `filter`, `expect` | JSON query; the number of matching documents is compared (`>` `>=` `<` `<=` `=` `!=` or a plain value) |
| `pipeline`, `expect` | JSON aggregation pipeline (`$out` and `$merge` are refused); a final `$count` without results counts as 0 |
| `validate: true` | `validate` every collection, which checks data and indexes |
| `indexes` | indexes that must exist, as `database.collection:index_name` |
| `name` | label of the query check in the report |

`filter` and `pipeline` are MongoDB Extended JSON, so dates are `{"$date": "2026-01-01T00:00:00Z"}`.

Custom checks: implement `Check` and register a `CheckProvider` bean.

## `notify`

| Option | Default | Meaning |
|---|---|---|
| `google-chat-webhook-env` | none | name of the variable holding the Google Chat webhook URL |
| `slack-webhook-env` | none | name of the variable holding the Slack webhook URL |
| `webhook.url-env` | none | name of the variable holding the URL that receives the JSON report |
| `webhook.authorization-env` | none | name of the variable holding the value of the `Authorization` header |
| `webhook.allow-insecure-http` | `false` | send to a plain `http://` URL too; the report and the token are then unencrypted |
| `email.host` | required | SMTP server |
| `email.port` | by `security` | 587, 465 or 25 |
| `email.security` | `starttls` | `starttls`, `tls` or `none` |
| `email.username`, `email.password-from-env` | none | SMTP login; the second names the variable with the password |
| `email.from`, `email.to` | required | sender and recipients |
| `on-success` | `false` | also notify about successful runs (failures are always sent) |

## `metrics`

Optional, `scheduled` mode only (see [Prometheus metrics](reporting.md#prometheus-metrics)).

| Option | Default | Meaning |
|---|---|---|
| `collection-documents` | none | collections (`database.collection`) whose document count is exposed as `mongo_restore_check_collection_documents{target,collection}` |

The list is explicit on purpose: a server can have thousands of collections, and each would add a time series per
target.

## `docker`

Usually not needed.

| Option | Default | Meaning |
|---|---|---|
| `host` | `DOCKER_HOST` | Docker daemon address |
| `network` | `none` | network of the database container: `none` (reached through `docker exec`; the image needs `bash`, `dd` and a `mongodb` user, as the official images have) or `bridge` (Docker's default network) |
| `connect-mode` | `auto` | used with `network: bridge` only: `published-port`, `container-ip`, or `auto` (published port on a host, container IP when the tool itself runs in Docker) |
| `backup-transfer` | `copy` | how the backup gets into the throwaway container: `copy` (through the Docker API, limited by the target's `restore-timeout`) or `mount` (read-only bind mount) |
| `work-dir` | system temp dir | where downloaded, and decrypted backups are stored |
| `stale-container-age` | `1h` | leftovers of a crashed run older than this are removed at the next run |
| `pull-timeout`, `check-timeout` | `15m`, `5m` | image pull and per-check limits |
