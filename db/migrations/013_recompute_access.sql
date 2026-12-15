ALTER TABLE tw.member ADD COLUMN can_recompute boolean NOT NULL DEFAULT false,
    ADD CONSTRAINT recompute_role CHECK (NOT can_recompute OR role='DATA');
GRANT UPDATE (can_recompute) ON tw.member TO tw_api;
ALTER TABLE tw.recompute ADD COLUMN requested_by uuid,
    ADD FOREIGN KEY (tenant_id,requested_by) REFERENCES tw.member(tenant_id,account_id);
GRANT SELECT ON tw.recompute TO tw_api;
GRANT INSERT (tenant_id,store_id,source,starts_at,ends_at,generation,definition,requested_by)
    ON tw.recompute TO tw_api,tw_worker;
ALTER POLICY tenant_scope ON tw.recompute
    WITH CHECK (tenant_id=tw.current_tenant() AND (current_user<>'tw_api' OR requested_by IS NOT NULL));

-- Member changes take an exclusive lock before replacing the grant rows.
CREATE FUNCTION tw.may_recompute(actor uuid, location uuid) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    PERFORM 1 FROM tw.member WHERE tenant_id=tw.current_tenant() AND account_id=actor FOR SHARE;
    RETURN EXISTS (
        SELECT FROM tw.member m JOIN tw.account a USING(account_id)
        JOIN tw.tenant t USING(tenant_id)
        JOIN tw.store s USING(tenant_id)
        JOIN tw.region r USING(tenant_id,region_id)
        WHERE m.tenant_id=tw.current_tenant() AND m.account_id=actor AND s.store_id=location
          AND m.role='DATA' AND m.can_recompute AND a.active AND m.active AND t.active AND s.active AND r.active
          AND (EXISTS (SELECT FROM tw.store_grant g WHERE g.tenant_id=m.tenant_id
                       AND g.account_id=actor AND g.store_id=location)
            OR EXISTS (SELECT FROM tw.region_grant g WHERE g.tenant_id=m.tenant_id
                       AND g.account_id=actor AND g.region_id=s.region_id))
        FOR SHARE OF m,a,t,s,r
    );
END $$;
REVOKE ALL ON FUNCTION tw.may_recompute(uuid,uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION tw.may_recompute(uuid,uuid) TO tw_worker;
