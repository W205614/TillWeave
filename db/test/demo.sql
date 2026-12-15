-- Standalone fixture for an empty test database. Never run on service startup.
\set ON_ERROR_STOP on
BEGIN;
\ir ../demo.sql
COMMIT;
