\set ON_ERROR_STOP on
SET plpgsql.check_asserts = on;
DO $$
BEGIN
    ASSERT NOT EXISTS (SELECT FROM pg_roles WHERE rolname=current_user
        AND (rolsuper OR rolbypassrls OR rolcreaterole OR rolcreatedb));
    ASSERT NOT pg_has_role('tw_migrate','MEMBER');
    ASSERT NOT has_schema_privilege('tw','CREATE');
    ASSERT NOT has_table_privilege('tw.migration','SELECT');
    IF current_user='tw_api' THEN
        ASSERT row_security_active('tw.notice_read');
        ASSERT NOT has_column_privilege('tw.notice_read','read_at','INSERT');
        ASSERT NOT has_table_privilege('tw.notice_read','UPDATE,DELETE');
    ELSE
        ASSERT NOT has_table_privilege('tw.notice_read','SELECT,INSERT,UPDATE,DELETE');
    END IF;
    ASSERT NOT EXISTS (SELECT FROM tw.tenant);
    ASSERT NOT EXISTS (SELECT FROM tw.store);
    ASSERT NOT EXISTS (SELECT FROM tw.region);
    BEGIN
        INSERT INTO tw.tenant(name) VALUES ('missing context');
        RAISE EXCEPTION 'unscoped write accepted';
    EXCEPTION WHEN insufficient_privilege THEN NULL;
    END;
END $$;

SELECT current_user = 'tw_api' AS api \gset
\if :api
DO $$ BEGIN
    ASSERT row_security_active('tw.window_selection');
    ASSERT row_security_active('tw.window_choice');
    ASSERT NOT has_column_privilege('tw.window_selection','selected_at','INSERT');
    ASSERT NOT has_table_privilege('tw.window_selection','UPDATE,DELETE');
    ASSERT NOT has_table_privilege('tw.window_choice','UPDATE,DELETE');
    ASSERT NOT EXISTS (SELECT FROM tw.window_choice);
    ASSERT NOT EXISTS (SELECT FROM tw.window_selection);
    ASSERT NOT has_column_privilege('tw.daily_target','published_at','INSERT');
    ASSERT NOT has_table_privilege('tw.daily_target','UPDATE');
    ASSERT NOT has_table_privilege('tw.daily_target','DELETE');
END $$;
BEGIN;
SET LOCAL tw.tenant_id = '00000000-0000-0000-0000-000000000001';
INSERT INTO tw.tenant VALUES (tw.current_tenant(),'one');
INSERT INTO tw.region VALUES (tw.current_tenant(),'10000000-0000-0000-0000-000000000001','R','north');
INSERT INTO tw.store VALUES (tw.current_tenant(),default,'10000000-0000-0000-0000-000000000001','A','first');
COMMIT;
BEGIN;
SET LOCAL tw.tenant_id = '00000000-0000-0000-0000-000000000002';
INSERT INTO tw.tenant VALUES (tw.current_tenant(),'two');
INSERT INTO tw.region VALUES (tw.current_tenant(),'10000000-0000-0000-0000-000000000002','R','south');
INSERT INTO tw.store VALUES (tw.current_tenant(),default,'10000000-0000-0000-0000-000000000002','A','second');
COMMIT;
\endif

DO $$ BEGIN
    ASSERT tw.current_tenant() IS NULL;
    ASSERT NOT EXISTS (SELECT FROM tw.store);
END $$;
BEGIN;
SET LOCAL tw.tenant_id = '00000000-0000-0000-0000-000000000001';
DO $$
BEGIN
    ASSERT (SELECT name FROM tw.tenant) = 'one';
    ASSERT (SELECT name FROM tw.region) = 'north';
    ASSERT (SELECT name FROM tw.store) = 'first';
    IF current_user='tw_worker' THEN
        BEGIN
            UPDATE tw.store SET name='forbidden';
            RAISE EXCEPTION 'worker modified organization';
        EXCEPTION WHEN insufficient_privilege THEN NULL;
        END;
        RETURN;
    END IF;
    UPDATE tw.store SET name='forbidden' WHERE tenant_id='00000000-0000-0000-0000-000000000002';
    ASSERT NOT FOUND;
    BEGIN
        INSERT INTO tw.store SELECT '00000000-0000-0000-0000-000000000002',
            gen_random_uuid(),'10000000-0000-0000-0000-000000000002','X','foreign';
        RAISE EXCEPTION 'foreign write accepted';
    EXCEPTION WHEN insufficient_privilege THEN NULL;
    END;
    BEGIN
        INSERT INTO tw.store SELECT tenant_id,gen_random_uuid(),region_id,code,name FROM tw.store;
        RAISE EXCEPTION 'duplicate code accepted';
    EXCEPTION WHEN unique_violation THEN NULL;
    END;
    BEGIN
        UPDATE tw.store SET region_id='10000000-0000-0000-0000-000000000002';
        RAISE EXCEPTION 'foreign region accepted';
    EXCEPTION WHEN foreign_key_violation THEN NULL;
    END;
END $$;
ROLLBACK;
DO $$ BEGIN
    ASSERT tw.current_tenant() IS NULL;
    ASSERT NOT EXISTS (SELECT FROM tw.store);
END $$;
BEGIN;
SET LOCAL tw.tenant_id = '00000000-0000-0000-0000-000000000002';
DO $$ BEGIN
    ASSERT (SELECT name FROM tw.store) = 'second';
END $$;
COMMIT;
