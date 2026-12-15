#!/bin/sh
set -eu
cd "$(dirname "$0")"
export MSYS_NO_PATHCONV=1
source_dir=$(pwd -W 2>/dev/null || pwd)
db=$(docker run --rm -d --network none --tmpfs /var/lib/postgresql \
    -e POSTGRES_HOST_AUTH_METHOD=trust -e POSTGRES_DB=tillweave \
    -e PGDATABASE=tillweave -v "$source_dir:/db:ro" \
    postgres@sha256:160c9d77c84f677c94b26bd4756374f9e5a482a2d225b727776e4d8ad864bf58)
trap 'docker stop -t 5 "$db" >/dev/null' EXIT
docker exec "$db" sh -ec '
    for i in $(seq 1 60); do
        if pg_isready -h 127.0.0.1 -U postgres -q; then break; fi
        sleep 1
    done
    psql -X -U postgres -f /db/bootstrap.sql
    sh /db/migrate.sh
    sh /db/migrate.sh
    for role in tw_api tw_worker; do
        psql -X -U "$role" -f /db/test/isolation.sql
    done
    psql -X -U tw_api -f /db/test/catalog.sql
    psql -X -U tw_api -f /db/test/demo.sql
'
