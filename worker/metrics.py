from dataclasses import dataclass
from datetime import datetime
from math import ceil


@dataclass(frozen=True)
class Window:
    store: str
    source: str
    start: datetime
    end: datetime


def sales(conn, store_id, window):
    control = conn.execute("""
        WITH latest AS (
            SELECT DISTINCT ON (batch) batch,delivery_id,manifest,revision
            FROM tw.delivery WHERE store_id=%s AND source=%s
            ORDER BY batch,revision DESC
        )
        SELECT d.delivery_id, f->>'file', p.filename IS NOT NULL, posted.delivery_id IS NOT NULL,
               (f->>'rows')::bigint
        FROM latest d CROSS JOIN LATERAL jsonb_array_elements(d.manifest->'files') f
        LEFT JOIN tw.delivery_part p ON p.tenant_id=tw.current_tenant()
            AND p.delivery_id=d.delivery_id AND p.filename=f->>'file'
        LEFT JOIN tw.posting posted ON posted.tenant_id=tw.current_tenant()
            AND posted.delivery_id=d.delivery_id
        WHERE (d.manifest->>'start')::timestamptz=%s AND (d.manifest->>'end')::timestamptz=%s
        ORDER BY d.delivery_id,f->>'file'
    """, (store_id, window.source, window.start, window.end)).fetchall()
    sources = {}
    inventory_rows = 0
    for _, filename, present, posted, rows in control:
        kind = filename.split("-")[0]
        group = sources.setdefault(kind, {"received": 0, "expected": 0, "posted": True})
        group["expected"] += 1
        group["received"] += int(present)
        group["posted"] &= posted
        if kind == "inventory":
            inventory_rows += rows

    def ready(kind):
        return kind in sources and sources[kind]["posted"]

    calendar = conn.execute("""
        SELECT revision,region_id,open_hours @> tstzrange(%s,%s,'[)')
        FROM tw.calendar_day WHERE store_id=%s
          AND business_date=(%s::timestamptz AT TIME ZONE 'Asia/Shanghai')::date
    """, (window.start, window.end, store_id, window.start)).fetchone()
    params = (store_id, window.source, window.start, window.end)
    payments = conn.execute("""
        SELECT f.order_id,sum(f.amount_fen),b.paid,b.line_status
        FROM tw.current_fact f JOIN tw.order_balance b USING (tenant_id,store_id,source,order_id)
        WHERE f.kind='payment' AND f.store_id=%s AND f.source=%s
          AND f.occurred_at >= %s AND f.occurred_at < %s
        GROUP BY f.order_id,b.paid,b.line_status
    """, params).fetchall()
    refunds, unmatched = conn.execute("""
        SELECT coalesce(sum(f.amount_fen),0),count(*) FILTER (WHERE b.refund_status<>'balanced')
        FROM tw.current_fact f JOIN tw.order_balance b USING (tenant_id,store_id,source,order_id)
        WHERE f.kind='refund' AND f.store_id=%s AND f.source=%s
          AND f.occurred_at >= %s AND f.occurred_at < %s
    """, params).fetchone()
    total = sum(int(payment[1]) for payment in payments)
    paid = total if ready("payment") else None
    refunded = int(refunds) if ready("refund") else None
    net = paid - refunded if paid is not None and refunded is not None else None
    reasons = []
    if not calendar:
        reasons.append("unknown_calendar")
    elif not calendar[2]:
        reasons.append("outside_hours")
    if net is None:
        reasons.append("incomplete")
    if unmatched:
        reasons.append("unreconciled_refund")
    products = []
    pending = []
    if paid is not None:
        # No line-level allocation is available for a split payment.
        for order, amount, full, status in payments:
            if amount != full or status != "balanced" or not ready("line"):
                reason = status if ready("line") else "incomplete_lines"
                pending.append({"order": order, "window_fen": int(amount),
                                "order_fen": int(full),
                                "reason": "split_payment" if amount != full else reason})
            else:
                products.append(order)
    return {
        "sources": sources,
        "inventory_rows": inventory_rows,
        "deliveries": sorted({str(row[0]) for row in control}),
        "calendar": calendar[0] if calendar else None,
        "region": str(calendar[1]) if calendar else None,
        "paid_fen": paid,
        "orders": len(payments) if paid is not None else None,
        "refund_fen": refunded,
        "net_fen": net,
        "net_10m": net_series(conn, params) if net is not None else None,
        "exclusions": reasons,
        "pending": sorted(pending, key=lambda p: p["order"]),
        "products": product_totals(conn, store_id, window.source, products)
                    if paid is not None and ready("line") else None,
    }


def net_series(conn, params):
    store, source, start, end = params
    values = [0] * ceil((end - start).total_seconds() / 600)
    for index, amount in conn.execute("""
        SELECT floor(extract(epoch FROM (occurred_at - %s::timestamptz)) / 600)::int,
               sum(CASE kind WHEN 'payment' THEN amount_fen ELSE -amount_fen END)
        FROM tw.current_fact
        WHERE kind IN ('payment','refund') AND store_id=%s AND source=%s
          AND occurred_at >= %s AND occurred_at < %s
        GROUP BY 1
    """, (start, store, source, start, end)):
        values[index] = int(amount)
    return values


def product_totals(conn, store_id, source, orders):
    rows = conn.execute("""
        SELECT s.code,sum(f.units),sum(f.amount_fen),count(DISTINCT f.order_id)
        FROM tw.current_fact f JOIN tw.sku s USING (tenant_id,sku_id)
        WHERE f.kind='line' AND f.store_id=%s AND f.source=%s AND f.order_id=ANY(%s)
        GROUP BY s.code ORDER BY s.code
    """, (store_id, source, orders))
    return {sku: {"units": int(units), "paid_fen": int(amount), "orders": count}
            for sku, units, amount, count in rows}
