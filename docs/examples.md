# Examples

Back to the [README](../README.md) · [Configuration](configuration.md) · [Reports and metrics](reporting.md)

All hosts and names are fictional. The commands are for a Linux shell; in PowerShell replace `\` at the end of a line
with a backtick.

## Try it with the bundled sample backup

From the repository root:

```bash
mvn -q -DskipTests package
java -jar target/mongo-restore-check-*.jar --spring.config.additional-location=file:examples/sample-backup/application-sample.yml
```

`examples/sample-backup/generate.sh` recreates the sample from `seed.js`.

## Make a backup worth checking

```bash
mongodump --uri="$MONGO_URI" --gzip --archive=/var/backups/mongodb/db-$(date +%F).archive.gz
cd /var/backups/mongodb && sha256sum db-$(date +%F).archive.gz > db-$(date +%F).archive.gz.sha256
```

For a replica set add `--oplog` (whole instance only) to get a consistent snapshot; the check replays it.

## A local directory or network share

```bash
docker run --rm \
  -v /var/run/docker.sock:/var/run/docker.sock \
  -v /var/backups/mongodb:/backups:ro \
  -v "$PWD/reports:/reports" \
  -e MONGO_RESTORE_CHECK_SOURCE_PATTERN='*.archive.gz' \
  -e MONGO_RESTORE_CHECK_SOURCE_CHECKSUM_SUFFIX=.sha256 \
  -e MONGO_RESTORE_CHECK_SOURCE_MAX_AGE=26h \
  -e MONGO_RESTORE_CHECK_TARGETS_0_IMAGE=mongo:8.0 \
  coderion/mongo-restore-check
```

## S3, SFTP and HTTP

See [application-example.yml](../examples/application-example.yml) for every option and
[Configuration](configuration.md#source-where-the-backup-comes-from) for their meaning. For S3:

```bash
docker run --rm \
  -v /var/run/docker.sock:/var/run/docker.sock \
  -v "$PWD/reports:/reports" \
  -e MONGO_RESTORE_CHECK_SOURCE_TYPE=s3 \
  -e MONGO_RESTORE_CHECK_SOURCE_BUCKET=example-backups \
  -e MONGO_RESTORE_CHECK_SOURCE_PREFIX=mongodb/daily/ \
  -e AWS_ACCESS_KEY_ID -e AWS_SECRET_ACCESS_KEY -e AWS_REGION \
  -e MONGO_RESTORE_CHECK_TARGETS_0_IMAGE=mongo:8.0 \
  coderion/mongo-restore-check
```

## Running continuously (scheduled mode)

```bash
docker compose up -d
```

[docker-compose.yml](../docker-compose.yml) runs the tool with the example configuration, serves metrics on
`127.0.0.1:8080` and keeps the reports in a volume. Copy and adapt the configuration first.
