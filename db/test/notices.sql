\set ON_ERROR_STOP on
-- A previous handler has left. The dispatcher can take over this already overdue lunch alert.
BEGIN;
SET LOCAL tw.tenant_id='a0000000-0000-0000-0000-000000000001';
UPDATE tw.member SET can_handle=true
WHERE tenant_id=tw.current_tenant() AND account_id IN (SELECT account_id FROM tw.account WHERE login IN ('viewer','dispatcher'));
INSERT INTO tw.handling(tenant_id,alert_id,version,evidence,actor_id,request_id,operation,
                        status,owner_id,note,deadline_action,deadline)
SELECT d.tenant_id,d.alert_id,1,d.revision,a.account_id,gen_random_uuid(),'ASSIGN',
       'OPEN',o.account_id,'','SET','2026-12-08 15:00+08'
FROM tw.latest_decline d CROSS JOIN tw.account a CROSS JOIN tw.account o
WHERE d.tenant_id=tw.current_tenant() AND d.source='lunch' AND d.conclusion='active'
  AND a.login='dispatcher' AND o.login='viewer';
UPDATE tw.member SET active=false
WHERE tenant_id=tw.current_tenant() AND account_id=(SELECT account_id FROM tw.account WHERE login='viewer');
COMMIT;
