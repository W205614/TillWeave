ALTER TABLE tw.member
    ADD COLUMN version bigint NOT NULL DEFAULT 1 CHECK (version>0),
    ADD COLUMN can_publish_targets boolean NOT NULL DEFAULT false,
    ADD COLUMN can_select_windows boolean NOT NULL DEFAULT false,
    ADD CONSTRAINT publish_targets_role CHECK (NOT can_publish_targets OR role='HQ'),
    ADD CONSTRAINT select_windows_role CHECK (NOT can_select_windows OR role='DATA');
GRANT UPDATE (version,can_publish_targets,can_select_windows) ON tw.member TO tw_api;

-- List only identities already associated with the current company.
CREATE FUNCTION tw.member_logins() RETURNS TABLE (account_id uuid, login text)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
    SELECT a.account_id,a.login FROM tw.account a JOIN tw.member m USING(account_id)
    WHERE m.tenant_id=tw.current_tenant() AND m.role<>'ADMIN' AND NOT a.platform_admin
$$;
REVOKE ALL ON FUNCTION tw.member_logins() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION tw.member_logins() TO tw_api;
