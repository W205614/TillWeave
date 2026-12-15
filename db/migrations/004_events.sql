-- Observations are immutable. Repeated events retain every contributing delivery.
ALTER TABLE tw.delivery ADD UNIQUE (tenant_id, delivery_id, store_id, source, revision);

CREATE TABLE tw.observation (
    tenant_id uuid NOT NULL,
    delivery_id uuid NOT NULL,
    store_id uuid NOT NULL,
    source text NOT NULL,
    revision integer NOT NULL,
    kind text NOT NULL CHECK (kind IN ('payment','line','refund','inventory')),
    event_key text NOT NULL,
    order_id text,
    occurred_at timestamptz,
    amount_fen bigint CHECK (amount_fen >= 0),
    sku_id uuid,
    units bigint CHECK (units >= 0),
    PRIMARY KEY (tenant_id, delivery_id, kind, event_key),
    FOREIGN KEY (tenant_id, delivery_id, store_id, source, revision)
        REFERENCES tw.delivery (tenant_id, delivery_id, store_id, source, revision),
    FOREIGN KEY (tenant_id, sku_id) REFERENCES tw.sku,
    CHECK ((kind='inventory') = (order_id IS NULL)),
    CHECK ((kind='inventory') = (amount_fen IS NULL)),
    CHECK ((kind='line') = (occurred_at IS NULL)),
    CHECK ((kind IN ('line','inventory')) = (sku_id IS NOT NULL)),
    CHECK ((sku_id IS NULL) = (units IS NULL))
);
CREATE INDEX observation_versions ON tw.observation
    (tenant_id,store_id,source,kind,event_key,revision DESC,delivery_id);
ALTER TABLE tw.observation ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON tw.observation USING (tenant_id = tw.current_tenant());
GRANT SELECT, INSERT ON tw.observation TO tw_worker;

CREATE VIEW tw.current_fact WITH (security_invoker=true) AS
SELECT DISTINCT ON (tenant_id,store_id,source,kind,event_key) *
FROM tw.observation
ORDER BY tenant_id,store_id,source,kind,event_key,revision DESC,delivery_id;
GRANT SELECT ON tw.current_fact TO tw_worker;

CREATE TABLE tw.posting (
    tenant_id uuid NOT NULL,
    delivery_id uuid NOT NULL,
    posted_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id,delivery_id),
    FOREIGN KEY (tenant_id,delivery_id) REFERENCES tw.delivery
);
ALTER TABLE tw.posting ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON tw.posting USING (tenant_id = tw.current_tenant());
GRANT SELECT, INSERT ON tw.posting TO tw_worker;

-- Aggregate each event independently before comparing order-level totals.
CREATE VIEW tw.order_balance WITH (security_invoker=true) AS
SELECT totals.*,
    CASE WHEN paid IS NULL THEN 'missing_payment'
         WHEN refunded > paid THEN 'excess_refund'
         ELSE 'balanced' END AS refund_status,
    CASE WHEN paid IS NULL THEN 'missing_payment'
         WHEN allocated IS NULL THEN 'missing_lines'
         WHEN allocated <> paid THEN 'amount_mismatch'
         ELSE 'balanced' END AS line_status
FROM (
SELECT tenant_id,store_id,source,order_id,
    sum(amount_fen) FILTER (WHERE kind='payment') AS paid,
    sum(amount_fen) FILTER (WHERE kind='line') AS allocated,
    coalesce(sum(amount_fen) FILTER (WHERE kind='refund'),0) AS refunded
FROM tw.current_fact WHERE order_id IS NOT NULL
GROUP BY tenant_id,store_id,source,order_id
) totals;
GRANT SELECT ON tw.order_balance TO tw_worker;
