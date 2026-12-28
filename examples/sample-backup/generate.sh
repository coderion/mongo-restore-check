#!/usr/bin/env bash
# Recreates sample.archive.gz (and its .sha256) from seed.js in a throwaway container.
set -euo pipefail
cd "$(dirname "$0")"

name=mrc-sample-$$
trap 'docker rm -f "$name" >/dev/null 2>&1 || true' EXIT
docker run -d --name "$name" mongo:8.0 >/dev/null
until docker exec "$name" mongosh --quiet --eval 1 >/dev/null 2>&1; do sleep 1; done
docker exec -i "$name" sh -c 'cat > /tmp/seed.js' < seed.js
docker exec "$name" sh -c 'mongosh --quiet /tmp/seed.js > /dev/null'
docker exec "$name" sh -c 'mongodump --quiet --db=shop --gzip --archive' > sample.archive.gz
sha256sum sample.archive.gz > sample.archive.gz.sha256
