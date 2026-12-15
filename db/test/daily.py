"""Isolated coverage examples posted by the real worker."""
import json
from datetime import datetime
from uuid import UUID

import psycopg

from worker.accounting import post
from worker.delivery import receive
from worker.metrics import Window
from worker.publication import calculate, publish
from worker.quality import COLUMNS


TENANT = UUID("d0000000-0000-0000-0000-000000000030")
DAY = "2026-12-08"


def configure():
    with psycopg.connect(user="tw_migrate") as db:
        db.execute("INSERT INTO tw.tenant VALUES (%s,'分段营业')", (TENANT,))
        region, = db.execute("""
            INSERT INTO tw.region(tenant_id,code,name) VALUES (%s,'DAILY','分段区') RETURNING region_id
        """, (TENANT,)).fetchone()
        db.execute("""
            INSERT INTO tw.account(login,password_hash)
            VALUES ('daily_admin','disabled'),('daily_reader','disabled'),('daily_results','disabled'),
                   ('daily_selector','disabled'),('daily_peer','disabled')
        """)
        db.execute("""
            INSERT INTO tw.member(tenant_id,account_id,role,can_select_windows)
            SELECT %s,account_id,CASE WHEN login='daily_admin' THEN 'ADMIN'
                                     WHEN login IN ('daily_reader','daily_results') THEN 'HQ'
                                     ELSE 'DATA' END,
                   login IN ('daily_selector','daily_peer')
            FROM tw.account WHERE login IN ('daily_admin','daily_reader','daily_results','daily_selector','daily_peer')
        """, (TENANT,))
        db.execute("""
            INSERT INTO tw.store(tenant_id,region_id,code,name,statistics_start)
            SELECT %s,%s,'D'||n,'分店'||n,'2026-12-01' FROM generate_series(1,17) n
        """, (TENANT,region))
        db.execute("""
            INSERT INTO tw.region_grant SELECT %s,account_id,%s FROM tw.account
            WHERE login IN ('daily_reader','daily_results','daily_selector','daily_peer')
        """, (TENANT,region))
        db.execute("""
            INSERT INTO tw.store_calendar(tenant_id,store_id,business_date,revision,region_id,shift_hours)
            SELECT tenant_id,store_id,'2026-12-08',1,region_id,CASE
                WHEN code IN ('D5','D6') THEN '{}'::tstzrange[]
                ELSE ARRAY[tstzrange('2026-12-08 10:00+08','2026-12-08 14:00+08'),
                           tstzrange('2026-12-08 17:00+08','2026-12-08 21:00+08')] END
            FROM tw.store WHERE tenant_id=%s
        """, (TENANT,))
        db.execute("""
            INSERT INTO tw.primary_source(tenant_id,store_id,version,effective_date,source,inventory,actor_id)
            SELECT tenant_id,store_id,1,'2026-12-01','cashier','NONE',account_id
            FROM tw.store CROSS JOIN tw.account WHERE tenant_id=%s AND code NOT IN ('D5','D6','D7')
              AND login='daily_admin'
        """, (TENANT,))

        new_region, = db.execute("""
            INSERT INTO tw.region(tenant_id,code,name) VALUES (%s,'TRANSFER','新区') RETURNING region_id
        """, (TENANT,)).fetchone()
        db.execute("""
            UPDATE tw.store SET region_id=%s WHERE tenant_id=%s AND code='D2'
        """, (new_region,TENANT))
        db.execute("""
            INSERT INTO tw.region_grant SELECT %s,account_id,%s FROM tw.account WHERE login IN ('daily_reader','daily_results')
        """, (TENANT,new_region))
        db.execute("""
            INSERT INTO tw.store_calendar(tenant_id,store_id,business_date,revision,region_id,shift_hours)
            SELECT tenant_id,store_id,'2099-12-08',1,region_id,
                   ARRAY[tstzrange('2099-12-08 10:00+08','2099-12-09 00:00+08')]
            FROM tw.store WHERE tenant_id=%s AND code='D1'
        """, (TENANT,))


def period_examples():
    with psycopg.connect(user="tw_migrate") as db:
        db.execute("""
            INSERT INTO tw.region(tenant_id,code,name)
            VALUES (%s,'CROSS','跨月区'),(%s,'PAIR','双店区'),(%s,'TIE','同率区'),(%s,'NEAR','近似区')
        """, (TENANT,)*4)
        db.execute("""
            INSERT INTO tw.store(tenant_id,region_id,code,name,statistics_start)
            SELECT tenant_id,region_id,shop,'周期店'||shop,starts
            FROM tw.region JOIN (VALUES ('CROSS','P1',DATE '2026-11-01'),('PAIR','P2','2026-12-08'),
                ('PAIR','P3','2026-12-08'),('NEAR','R1','2026-12-08'),('NEAR','R2','2026-12-08')) sample(code,shop,starts) USING(code)
            WHERE tenant_id=%s
        """, (TENANT,))
        db.execute("""
            INSERT INTO tw.account(login,password_hash)
            VALUES ('period_reader','disabled'),('period_manager','disabled'),('region_reader','disabled')
        """)
        db.execute("""
            INSERT INTO tw.member(tenant_id,account_id,role,can_export,can_publish_targets)
            SELECT %s,account_id,CASE login WHEN 'period_reader' THEN 'HQ' WHEN 'region_reader' THEN 'REGION' ELSE 'MANAGER' END,
                   login='period_reader',login='period_reader'
            FROM tw.account WHERE login IN ('period_reader','period_manager','region_reader')
        """, (TENANT,))
        db.execute("""
            INSERT INTO tw.store_grant
            SELECT tenant_id,account_id,store_id FROM tw.store CROSS JOIN tw.account
            WHERE tenant_id=%s AND ((login='period_reader' AND code IN ('P1','P2','P3'))
                OR (login='region_reader' AND code IN ('P2','P3','R1','R2'))
                OR (login='period_manager' AND code='P2'))
        """, (TENANT,))
        db.execute("""
            INSERT INTO tw.primary_source(tenant_id,store_id,version,effective_date,source,inventory,actor_id)
            SELECT tenant_id,store_id,1,statistics_start,'cashier','NONE',account_id
            FROM tw.store CROSS JOIN tw.account WHERE tenant_id=%s AND code IN ('P1','P2','P3','R1','R2') AND login='daily_admin'
        """, (TENANT,))
        db.execute("""
            INSERT INTO tw.store_calendar(tenant_id,store_id,business_date,revision,region_id,shift_hours)
            SELECT tenant_id,store_id,d,1,
                CASE WHEN code='R1' AND d='2026-12-08' THEN
                    (SELECT region_id FROM tw.region WHERE tenant_id=tw.store.tenant_id AND code='TIE')
                    ELSE region_id END,
                CASE WHEN code='P1' AND d NOT IN ('2026-11-30','2026-12-01') THEN '{}'::tstzrange[]
                     ELSE ARRAY[tstzrange((d+TIME '10:00') AT TIME ZONE 'Asia/Shanghai',
                                         (d+TIME '14:00') AT TIME ZONE 'Asia/Shanghai')] END
            FROM tw.store CROSS JOIN (SELECT DATE '2026-11-01'+n d FROM generate_series(0,60) n
                                      UNION ALL SELECT DATE '2099-12-08') dates
            WHERE tenant_id=%s AND code IN ('P1','P2','P3','R1','R2') AND d>=statistics_start
                AND NOT (code='R1' AND d='2026-12-11')
        """, (TENANT,))
        # Historical publications are fixture data. Only the migration role can supply published_at.
        db.execute("""
            INSERT INTO tw.daily_target(tenant_id,store_id,business_date,revision,amount_fen,
                                        published_by,published_at,reason,request_id)
            SELECT tenant_id,store_id,d,r,amount,account_id,'2026-11-01 12:00+08','示例计划',gen_random_uuid()
            FROM tw.store JOIN (VALUES
              ('P1',DATE '2026-11-30',1,75000),('P1','2026-11-30',2,80000),('P1','2026-12-01',1,80000),
              ('P2','2026-12-08',1,100000),('P3','2026-12-08',1,50000),('P2','2026-12-09',1,100000),
              ('P2','2026-12-10',1,100000),('P3','2026-12-10',1,50000),('P2','2099-12-08',1,25000),
              ('R1','2026-12-08',1,50000),('R2','2026-12-08',1,50000)
            ) targets(code,d,r,amount) USING(code) CROSS JOIN tw.account
            WHERE tenant_id=%s AND login='period_reader'
        """, (TENANT,))


def deliver(conn, store, start, end, key, paid, refund, *, day=DAY, source="cashier", copies=1, order=None, revision=1):
    files = {}
    control = []
    instant = f"{day}T{start:02}:30:00+08:00"
    order = order or key
    for kind,amount in (("payment",paid),("refund",refund)):
        name = f"{kind}-1.csv"
        event = f"{order},{key}-{kind},{instant},{amount}\n" if amount else ""
        files[name] = (",".join(COLUMNS[kind])+"\n"+copies*event).encode()
        control.append(dict(file=name,rows=copies if amount else 0,amount_fen=copies*amount))
    begins = f"{day}T{start:02}:00:00+08:00"
    ends = f"{day}T{end:02}:00:00+08:00"
    manifest = dict(source=source,store=store,batch=f"{key}-{start}",revision=revision,
                    start=begins,end=ends,deadline=ends,files=control)
    receipt = receive(conn,TENANT,{store},json.dumps(manifest).encode(),files)
    post(conn,TENANT,{store},receipt.delivery_id)
    return Window(store,source,datetime.fromisoformat(begins),datetime.fromisoformat(ends))


def recompute(conn, windows):
    # Preserve a first decision and exercise actual publication after each change.
    stores = ("D13","D14","D15","D16")
    with psycopg.connect(user="tw_migrate") as db:
        db.execute("""
            INSERT INTO tw.window_selection(tenant_id,store_id,business_date,revision,source,source_version,
                calendar_revision,definition,actor_id,request_id,reason)
            SELECT tenant_id,store_id,'2026-12-08',1,'cashier',1,1,3,account_id,gen_random_uuid(),'首次核定'
            FROM tw.store CROSS JOIN tw.account WHERE tenant_id=%s AND code=ANY(%s) AND login='daily_selector'
        """, (TENANT,list(stores)))
        db.execute("""
            INSERT INTO tw.window_choice
            SELECT tenant_id,store_id,business_date,revision,version_id,starts_at<>'2026-12-08 18:00+08'
            FROM tw.window_selection JOIN tw.metric_version USING(tenant_id,store_id) WHERE tenant_id=%s
        """, (TENANT,))
    for shop in ("D13","D16"):
        deliver(conn,shop,10,14,"later",400,0,day="2026-12-09")
    deliver(conn,"D14",10,14,"lunch",99000,10000,revision=2)
    extra = deliver(conn,"D15",19,20,"another",0,0)
    changed = [w for w in windows if w.store in ("D13","D14","D15")]
    publish(conn,TENANT,calculate(conn,TENANT,changed+[extra]))


if __name__ == "__main__":
    configure()
    period_examples()
    with psycopg.connect(autocommit=True) as conn:
        windows = []
        for shop in ("D1","D2","D3","D4","D8","D17","D13","D14","D15","D16"):
            windows.append(deliver(conn,shop,10,14,"lunch",100000,10000,copies=2 if shop=="D8" else 1))
            if shop!="D2":
                windows.append(deliver(conn,shop,17,21,"dinner",80000,5000))
        windows.append(deliver(conn,"D1",10,14,"foreign",90000,0,source="other"))
        for shop in ("D3","D17","D13","D14","D15","D16"):
            windows.append(deliver(conn,shop,18,20,"middle",0,0))
        deliver(conn,"D4",15,16,"break",500,0)
        deliver(conn,"D6",10,14,"closed",500,0)
        deliver(conn,"D9",10,14,"original",500,0,day="2026-12-07")
        windows.append(deliver(conn,"D9",10,14,"return",0,500,order="original"))
        windows.append(deliver(conn,"D9",17,21,"empty",0,0))
        windows.append(deliver(conn,"D10",10,14,"empty1",0,0))
        windows.append(deliver(conn,"D10",17,21,"empty2",0,0))
        windows.append(deliver(conn,"D11",10,14,"morning",0,0))
        windows.append(deliver(conn,"D11",17,21,"evening",0,0))
        windows.append(deliver(conn,"D11",10,21,"spans-break",0,0))
        windows.append(deliver(conn,"D12",10,14,"morning",100000,10000))
        windows.append(deliver(conn,"D12",17,21,"evening",80000,5000))
        windows.append(deliver(conn,"D12",17,19,"double-count",0,0))
        windows.append(deliver(conn,"P1",10,14,"monday",90000,0,day="2026-11-30"))
        windows.append(deliver(conn,"P1",10,14,"tuesday",60000,0,day="2026-12-01"))
        windows.append(deliver(conn,"R1",10,14,"same",50000,0))
        windows.append(deliver(conn,"R2",10,14,"near",49999,0))
        for n in (8,9,10):
            windows.append(deliver(conn,"P2",10,14,f"pair-a{n}",90000,0,day=f"2026-12-{n:02}"))
            if n!=10:
                windows.append(deliver(conn,"P3",10,14,f"pair-b{n}",60000,0,day=f"2026-12-{n:02}"))
        publish(conn,TENANT,calculate(conn,TENANT,windows))
        recompute(conn,windows)
