#!/bin/sh
# Explicit bootstrap for an isolated synthetic installation only.
set -eu
cd "$(dirname "$0")/.."
export MSYS_NO_PATHCONV=1
test -n "${COMPOSE_PROJECT_NAME:-}"
test "${#TW_DEMO_PASSWORD}" -ge 16
test "${#TW_DEMO_PASSWORD}" -le 72
case "$TW_DEMO_PASSWORD" in *[!A-Za-z0-9_-]*) echo "Use a random URL-safe demo password" >&2; exit 1;; esac
compose() {
    if [ -n "${TW_IMAGE_FILE:-}" ]; then
        set -- -f "$TW_IMAGE_FILE" "$@"
    fi
    docker compose -f compose.yml -f compose.app.yml "$@"
}
# Serialize initialization against real account creation. The marker exists only on demo volumes.
{
    cat <<'SQL'
BEGIN;
    CREATE TEMP TABLE demo_password (value text) ON COMMIT DROP;
    COPY demo_password FROM STDIN;
SQL
    printf '%s\n' "$TW_DEMO_PASSWORD"
    cat <<'SQL'
\.
LOCK TABLE tw.account,tw.tenant IN SHARE ROW EXCLUSIVE MODE;
SELECT to_regclass('tw.demo_seeded') IS NULL AS new_database \gset
\if :new_database
    DO $$ BEGIN
        IF EXISTS(SELECT FROM tw.account) OR EXISTS(SELECT FROM tw.tenant) THEN
            RAISE EXCEPTION 'Expected empty demo database';
        END IF;
    END $$;
    CREATE TABLE tw.demo_seeded (complete boolean NOT NULL);
    INSERT INTO tw.demo_seeded VALUES (false);
    CREATE EXTENSION IF NOT EXISTS pgcrypto WITH SCHEMA public;
    SET LOCAL ROLE tw_api;
SQL
    cat db/demo.sql
    cat <<'SQL'
    RESET ROLE;
    INSERT INTO tw.account(login,password_hash)
        SELECT name,public.crypt(value,public.gen_salt('bf',12))
        FROM unnest(ARRAY['viewer','captain','dispatcher','auditor','uploader','operator']) name
        CROSS JOIN demo_password;
    INSERT INTO tw.member(tenant_id,account_id,role,can_export,can_assign,can_import,can_recompute)
        SELECT tenant_id,account_id,
            CASE login WHEN 'captain' THEN 'MANAGER' WHEN 'auditor' THEN 'AUDITOR'
                WHEN 'uploader' THEN 'DATA' WHEN 'operator' THEN 'DATA' ELSE 'HQ' END,
            login='viewer' AND name='甲企业',login='dispatcher',login='uploader',login='operator'
        FROM tw.tenant CROSS JOIN tw.account WHERE name='甲企业' OR login='viewer';
    INSERT INTO tw.region_grant
        SELECT tenant_id,account_id,region_id FROM tw.region CROSS JOIN tw.account
        WHERE code='E' AND login='viewer';
    INSERT INTO tw.store_grant
        SELECT tenant_id,account_id,store_id FROM tw.store JOIN tw.member USING(tenant_id)
        JOIN tw.account USING(account_id)
        WHERE (code='A' AND login IN ('captain','dispatcher'))
           OR (code='B' AND login IN ('uploader','operator'));
\endif
COMMIT;
SQL
} | compose exec -T db psql -XAtq -v ON_ERROR_STOP=1 -U postgres -d tillweave > /dev/null
unset TW_DEMO_PASSWORD
if [ "$(compose exec -T db psql -XAtq -v ON_ERROR_STOP=1 -U postgres -d tillweave -c 'select complete from tw.demo_seeded')" = t ]; then
    echo "Demo already installed"
    exit 0
fi
compose run --rm -T --no-deps --entrypoint sh \
    -v ./demo/generate.py:/app/demo/generate.py:ro \
    -v ./demo/prepare.py:/app/demo/prepare.py:ro worker \
    -ec 'PGPASSWORD=$(cat /run/secrets/db_worker); export PGPASSWORD; exec python -m demo.prepare partial'
compose exec -T db psql -Xq -v ON_ERROR_STOP=1 -U postgres -d tillweave -c 'update tw.demo_seeded set complete=true'
echo "Demo installed"
