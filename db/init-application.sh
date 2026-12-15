#!/bin/sh
# Runs once during first initialization, in a subshell of the Postgres entrypoint.
(
    set -eu
    api=$(cat /run/secrets/db_api)
    worker=$(cat /run/secrets/db_worker)
    test "$api" != "$worker"
    for role in api worker; do
        password=$(cat "/run/secrets/db_$role")
        test -n "$password"
        test "$password" != "$POSTGRES_PASSWORD"
        test "$password" != "$(cat /run/secrets/db_migrate)"
        printf '%s\n%s\n' "$password" "$password" |
            psql -X -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB" -c "\\password tw_$role"
    done
)
