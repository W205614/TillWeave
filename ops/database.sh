#!/bin/sh
# The target directory must be access-controlled and outside all build contexts.
set -eu
umask 077
export MSYS_NO_PATHCONV=1
: "${COMPOSE_PROJECT_NAME:?Set the exact Compose project name}"
: "${2:?Usage: sh ops/database.sh backup-or-restore directory}"
dir=$2
compose() {
    docker compose -f compose.yml -f compose.app.yml "$@"
}
database() {
    compose exec -T db "$@"
}
sql() {
    database psql -XAtq -v ON_ERROR_STOP=1 -U postgres -d tillweave -c "$1"
}
stopped() {
    running=$(compose ps --status running --services)
    if printf '%s\n' "$running" | grep -Eq '^(web|api|worker|migrate)$'; then
        echo "Stop application services and migrations before database maintenance" >&2
        exit 1
    fi
    test "$(sql "select count(*) from pg_stat_activity where datname=current_database()
        and backend_type='client backend' and pid<>pg_backend_pid()")" = 0
}
stopped
case "$1" in
    backup)
        mkdir "$dir"
        printf '%s\n' "$COMPOSE_PROJECT_NAME" > "$dir/project"
        sql "show server_version_num" > "$dir/version"
        sql "select version,filename,digest from tw.migration order by version" > "$dir/migrations"
        compose ps -aq | while read -r id; do
            docker inspect --format '{{.Name}} {{.Image}}' "$id"
        done > "$dir/images"
        database pg_dumpall -U postgres --roles-only --no-role-passwords > "$dir/roles.sql"
        database pg_dump -U postgres -d tillweave --format=custom > "$dir/database.dump"
        database pg_restore --list < "$dir/database.dump" > "$dir/archive.list"
        (cd "$dir" && sha256sum project version migrations images roles.sql database.dump archive.list > SHA256SUMS)
        echo "Backup complete. Verify on an isolated copy before upgrading."
        ;;
    restore)
        # Never overwrite a migrated database or replay privileged cluster SQL.
        (cd "$dir" && sha256sum -c SHA256SUMS)
        test "$(cat "$dir/project")" != "$COMPOSE_PROJECT_NAME"
        test "$(cut -c1-2 "$dir/version")" = "$(sql 'show server_version_num' | cut -c1-2)"
        test "$(sql "select count(*) from pg_class where relnamespace='tw'::regnamespace")" = 0
        test "$(sql "select count(*) from pg_roles where rolname in ('tw_migrate','tw_api','tw_worker')")" = 3
        # The fresh bootstrap already owns schema tw. Preserve ownership and ACLs of every object.
        test "$(grep -c ' SCHEMA - tw ' "$dir/archive.list")" = 1
        list="/dev/shm/restore-$(openssl rand -hex 12).list"
        sed '/ SCHEMA - tw /d' "$dir/archive.list" | database sh -ec 'umask 077; cat > "$1"' sh "$list"
        database pg_restore -U postgres --exit-on-error --single-transaction --use-list="$list" \
            --dbname=tillweave < "$dir/database.dump"
        sql "select version,filename,digest from tw.migration order by version" | cmp - "$dir/migrations"
        echo "Restored migration history matches the backup. Verify business data before starting services."
        ;;
    *)
        echo "Expected backup or restore" >&2
        exit 2
        ;;
esac
