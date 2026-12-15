-- Run once on an empty, dedicated cluster as its administrator.
\set ON_ERROR_STOP on
BEGIN;
CREATE ROLE tw_migrate LOGIN;
CREATE ROLE tw_api LOGIN;
CREATE ROLE tw_worker LOGIN;

REVOKE ALL ON DATABASE :"DBNAME" FROM PUBLIC;
GRANT CONNECT ON DATABASE :"DBNAME" TO tw_migrate, tw_api, tw_worker;
REVOKE ALL ON SCHEMA public FROM PUBLIC;
CREATE SCHEMA tw AUTHORIZATION tw_migrate;
ALTER DATABASE :"DBNAME" SET search_path = pg_catalog, tw;
COMMIT;
