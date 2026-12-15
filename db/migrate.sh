#!/bin/sh
set -eu
cd "$(dirname "$0")"

# Hold the same transaction lock for both the history check and DDL.
set -- migrations/*.sql
manifest=$(sha256sum "$@")
script=$(
    echo 'BEGIN;'
    echo 'SELECT pg_advisory_xact_lock(584301);'
    echo 'CREATE TABLE IF NOT EXISTS tw.migration (
        version integer PRIMARY KEY, filename text UNIQUE NOT NULL,
        digest text NOT NULL, installed_at timestamptz NOT NULL DEFAULT now()
    );'
    i=0
    for file do
        i=$((i+1))
        case "$file" in
            migrations/"$(printf '%03d' "$i")"_*.sql) ;;
            *) echo "Out of sequence: $file" >&2; exit 1 ;;
        esac
        digest=$(printf '%s\n' "$manifest" | awk -v f="$file" '$2==f {print $1}')
        test "${#digest}" = 64
        cat <<SQL
SELECT EXISTS(SELECT FROM tw.migration WHERE version=$i) AS installed \gset
\if :installed
    DO \$\$ BEGIN
        IF NOT EXISTS (SELECT FROM tw.migration WHERE version=$i
                       AND filename='$file' AND digest='$digest') THEN
            RAISE EXCEPTION 'Changed migration: $file';
        END IF;
    END \$\$;
\else
    \i $file
    INSERT INTO tw.migration(version,filename,digest) VALUES ($i,'$file','$digest');
\endif
SQL
    done
    cat <<SQL
DO \$\$ BEGIN
    IF (SELECT count(*) FROM tw.migration) <> $i THEN
        RAISE EXCEPTION 'Unexpected database version';
    END IF;
END \$\$;
COMMIT;
SQL
)
printf '%s\n' "$script" | psql -X -U tw_migrate -v ON_ERROR_STOP=1
