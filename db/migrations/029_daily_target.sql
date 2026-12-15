CREATE TABLE tw.daily_target (
    tenant_id uuid NOT NULL,
    store_id uuid NOT NULL,
    business_date date NOT NULL,
    revision integer NOT NULL CHECK (revision>0),
    amount_fen bigint NOT NULL CHECK (amount_fen>0),
    published_by uuid NOT NULL,
    published_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    reason text NOT NULL CHECK (btrim(reason)<>''),
    request_id uuid NOT NULL,
    PRIMARY KEY (tenant_id,store_id,business_date,revision),
    FOREIGN KEY (tenant_id,store_id) REFERENCES tw.store,
    FOREIGN KEY (tenant_id,published_by) REFERENCES tw.member,
    -- Use the actual insertion time, including when this transaction waited across midnight.
    CHECK (business_date>(published_at AT TIME ZONE 'Asia/Shanghai')::date)
);
ALTER TABLE tw.daily_target ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON tw.daily_target USING (tenant_id=tw.current_tenant());
GRANT SELECT ON tw.daily_target TO tw_api;
GRANT INSERT (tenant_id,store_id,business_date,revision,amount_fen,published_by,reason,request_id)
    ON tw.daily_target TO tw_api;
