-- Expose missing filenames only. The view owner must apply the tenant boundary explicitly.
CREATE VIEW tw.pending_deliveries WITH (security_barrier=true) AS
SELECT d.tenant_id,d.store_id,d.delivery_id,d.source,d.batch,d.revision,
       d.manifest->>'start' AS starts_at,d.manifest->>'end' AS ends_at,
       (d.manifest->>'deadline')::timestamptz AS deadline,
       jsonb_agg(f->>'file' ORDER BY f->>'file') AS missing
FROM tw.delivery d CROSS JOIN LATERAL jsonb_array_elements(d.manifest->'files') f
WHERE d.tenant_id=tw.current_tenant()
  AND NOT EXISTS (
      SELECT FROM tw.delivery newer WHERE newer.tenant_id=d.tenant_id AND newer.store_id=d.store_id
          AND newer.source=d.source AND newer.batch=d.batch AND newer.revision>d.revision
  )
  AND NOT EXISTS (SELECT FROM tw.posting p WHERE p.tenant_id=d.tenant_id AND p.delivery_id=d.delivery_id)
  AND NOT EXISTS (
      SELECT FROM tw.delivery_part p WHERE p.tenant_id=d.tenant_id
          AND p.delivery_id=d.delivery_id AND p.filename=f->>'file'
  )
GROUP BY d.tenant_id,d.delivery_id;
GRANT SELECT ON tw.pending_deliveries TO tw_api;
