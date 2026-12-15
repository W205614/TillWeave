#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
export MSYS_NO_PATHCONV=1
project="tillweave-test-$(openssl rand -hex 6)"
TW_DB_ADMIN=$(openssl rand -hex 32)
TW_DB_MIGRATE=$(openssl rand -hex 32)
export TW_DB_ADMIN TW_DB_MIGRATE
compose() {
    docker compose -p "$project" -f compose.yml -f db/test/compose.yml "$@"
}
sql() {
    compose exec -T db psql -X -v ON_ERROR_STOP=1 -U postgres -d tillweave -Atc "$1"
}
trap 'compose down' EXIT
compose config -q
compose up -d
test "$(docker wait "$(compose ps -aq probe)")" = 0
test "$(compose logs --no-log-prefix probe)" = ready
sql "INSERT INTO tw.tenant(name) VALUES ('restart marker')"
compose down
compose up -d
test "$(sql "SELECT name FROM tw.tenant")" = 'restart marker'
test "$(sql "SELECT count(*) FROM tw.migration")" = "$(ls db/migrations/*.sql | wc -l | tr -d ' ')"
compose down
if compose -f db/test/drift.yml up -d; then
    echo 'Drift did not block startup' >&2
    exit 1
fi
compose logs migrate | grep 'Changed migration: migrations/001_organization.sql'
test "$(docker inspect -f '{{.State.Status}}' "$(compose ps -aq probe)")" = created
test "$(sql "SELECT name FROM tw.tenant")" = 'restart marker'
echo "Verified restart and migration failure. Test volume: ${project}_pgdata"
