#!/bin/sh
# psql encrypts the password on the client. Never interpolate it into SQL.
(
    set -eu
    secret=$(cat /run/secrets/db_migrate)
    test -n "$secret"
    test "$secret" != "$POSTGRES_PASSWORD"
    printf '%s\n%s\n' "$secret" "$secret" |
        psql -X -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB" -c '\password tw_migrate'
)
