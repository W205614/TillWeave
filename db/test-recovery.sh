#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
export MSYS_NO_PATHCONV=1
source_project="tillweave-recovery-$(openssl rand -hex 6)"
target="$source_project-copy"
TW_DB_ADMIN=$(openssl rand -hex 32)
TW_DB_MIGRATE=$(openssl rand -hex 32)
TW_DB_API=$(openssl rand -hex 32)
TW_DB_WORKER=$(openssl rand -hex 32)
TW_DEMO_PASSWORD=$(openssl rand -hex 24)
export TW_DB_ADMIN TW_DB_MIGRATE TW_DB_API TW_DB_WORKER TW_DEMO_PASSWORD
export COMPOSE_PROJECT_NAME=$source_project
compose() {
    docker compose -f compose.yml -f compose.app.yml -f db/test/app.yml "$@"
}
sql() {
    compose exec -T db psql -XAtq -v ON_ERROR_STOP=1 -U postgres -d tillweave -c "$1"
}
check_data() {
    sql "select (select count(*) from tw.tenant),(select count(*) from tw.store),
       (select count(*) from tw.member),(select count(*) from tw.store_grant),
       (select count(*) from tw.decline),(select count(*) from tw.delivery_part),
       (select count(*) from tw.metric_version),(select count(*) from tw.audit),
       (select md5(string_agg(result::text,',' order by version_id)) from tw.metric_version),
       (select md5(string_agg(password_hash,',' order by account_id)) from tw.account)"
}
trap 'COMPOSE_PROJECT_NAME=$source_project compose down; COMPOSE_PROJECT_NAME=$target compose down' EXIT
compose up -d --wait db
compose build worker
migrate_through() {
    compose run --rm -T --no-deps --entrypoint sh migrate -ec '
        mkdir -p /tmp/old/migrations
        cp /db/migrate.sh /tmp/old/
        for file in /db/migrations/*.sql; do
            cp "$file" /tmp/old/migrations/
            case "$file" in */"$1"_*.sql) break ;; esac
        done
        PGPASSWORD=$(cat /run/secrets/db_migrate)
        export PGPASSWORD
        sh /tmp/old/migrate.sh' sh "$1"
}
migrate_through 021
sh demo/install.sh
test "$(sql 'select max(version) from tw.migration')" = 21
sql "insert into tw.handling(tenant_id,alert_id,version,evidence,actor_id,request_id,operation,status,owner_id,note)
    select e.tenant_id,e.alert_id,1,e.revision,a.account_id,gen_random_uuid(),'CONFIRM','CONFIRMED',a.account_id,'legacy'
    from tw.decline_evidence e join tw.member m using(tenant_id) join tw.account a using(account_id)
    where a.login='captain' order by e.alert_id limit 1"
before=$(check_data)
mkdir -p .local
dir=".local/$source_project"
sh ops/database.sh backup "$dir"
export COMPOSE_PROJECT_NAME=$target
compose up -d --wait db
sh ops/database.sh restore "$dir"
test "$before" = "$(check_data)"
if sh ops/database.sh restore "$dir"; then
    echo 'Reused target was not rejected' >&2
    exit 1
fi
claim_digest() {
    sql "select md5(pg_get_functiondef('tw.claim_recompute()'::regprocedure) ||
                    pg_get_functiondef('tw.claim_upload()'::regprocedure))"
}
expect_rollback() {
    if compose run --rm -T --no-deps --entrypoint sh migrate -ec '
            cp -r /db /tmp/fault
            echo "SELECT 1/0;" >> "/tmp/fault/migrations/$1"
            PGPASSWORD=$(cat /run/secrets/db_migrate)
            export PGPASSWORD
            sh /tmp/fault/migrate.sh' sh "$1"; then
        echo 'Injected failure did not stop migration' >&2
        exit 1
    fi
}
claim_before=$(claim_digest)
expect_rollback 034_queue_readers.sql
test "$(claim_digest)" = "$claim_before"
test "$(sql "select to_regclass('tw.window_selection') is null and to_regclass('tw.window_choice') is null")" = t
test "$(sql "select to_regprocedure('tw.day_conflicts(uuid[],date,date)') is null")" = t
test "$(sql "select max(version),to_regclass('tw.continuous_inventory') is null,to_regclass('tw.pending_deliveries') is null,to_regclass('tw.primary_source') is null,to_regclass('tw.daily_target') is null,to_regclass('tw.notice_read') is null from tw.migration")" = '21|t|t|t|t|t'
test "$before" = "$(check_data)"
test "$(sql "select count(*) from information_schema.columns where table_schema='tw' and table_name='handling' and column_name='deadline'")" = 0
# Exercise replacement of an already installed day_conflicts, including a failed upgrade.
migrate_through 034
test "$(sql 'select max(version) from tw.migration')" = 34
test "$(claim_digest)" != "$claim_before"
conflict_digest() {
    sql "select md5(pg_get_functiondef('tw.day_conflicts(uuid[],date,date)'::regprocedure))"
}
conflict_before=$(conflict_digest)
expect_rollback 035_day_conflicts.sql
test "$(sql 'select max(version) from tw.migration')" = 34
test "$(conflict_digest)" = "$conflict_before"
test "$before" = "$(check_data)"
compose run --rm -T --no-deps migrate
test "$(conflict_digest)" != "$conflict_before"
test "$(sql 'select max(version) from tw.migration')" = "$(ls db/migrations/*.sql | wc -l | tr -d ' ')"
test "$before" = "$(check_data)"
test "$(sql "select count(*) from tw.handling where note='legacy' and deadline is null and deadline_action='KEEP'")" = 1
test "$(sql "select count(*) from tw.window_selection")" = 0
test "$(sql "select count(*) from tw.primary_source")" = 0
test "$(sql "select count(*) from tw.notice_read")" = 0
test "$(sql "set role tw_api; select count(*) from tw.day_conflicts('{}'::uuid[],'2026-12-08','2026-12-08')")" = 0
test "$(sql "select count(*) from tw.daily_target")" = 0
test "$(sql "select count(*) from tw.metric_version where primary_version is not null")" = 0
test "$(sql "select count(*) from tw.continuous_inventory")" = 0
test "$(sql "set role tw_api; select count(*) from tw.pending_deliveries")" = 0
test "$(sql "set role tw_api; set tw.tenant_id='a0000000-0000-0000-0000-000000000001';
    select batch,jsonb_array_length(missing) from tw.pending_deliveries")" = 'B-2026-12-08|2'
test "$(sql "set role tw_api; select count(*) from tw.metric_version")" = 0
test "$(sql "set role tw_api; set tw.tenant_id='a0000000-0000-0000-0000-000000000001';
    select m.result->>'net_fen' from tw.metric_version m join tw.store s using(tenant_id,store_id)
    where code='A' and source='demo' and starts_at='2026-12-08 18:00+08'")" = 126000
export COMPOSE_PROJECT_NAME=$source_project
test "$(sql 'select max(version) from tw.migration')" = 21
test "$before" = "$(check_data)"
echo "Verified restore, rollback and upgrade. Synthetic backup $dir"
