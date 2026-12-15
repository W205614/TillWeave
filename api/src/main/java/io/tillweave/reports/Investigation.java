package io.tillweave.reports;

import io.tillweave.reports.PublishedPair.Window;
import io.tillweave.reports.PublishedPair.Pair;
import jakarta.servlet.http.HttpSession;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.security.Principal;
import java.time.Instant;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/companies/{company}/stores/{store}")
class Investigation {
    private final PublishedPair publications;
    private final JdbcClient db;

    Investigation(PublishedPair publications, JdbcClient db) {
        this.publications = publications;
        this.db = db;
    }

    record Sales(String paid, String units, long orders) {}
    record Product(String sku, String label, String category, Sales current, Sales baseline, String change) {}
    record Segment(int start, int end, String state, String current, String baseline, String change) {}
    record InvestigationResult(boolean stale, String paidChange, String refundChange, String pending,
                               String baselinePending, List<Product> products, String selected,
                               List<Segment> segments, String gap) {}

    void validate(UUID company, InquiryFrames.Location row, InquiryFrames.Selection selection,
                  Principal user, HttpSession session) {
        var pair = publications.read(company,row.store(),row.current().version(),row.baseline().version(),user,session);
        if (pair.current().stale()) throw new ResponseStatusException(HttpStatus.CONFLICT);
        var from = selection.from();
        var until = selection.until();
        if ((from==null)!=(until==null) ||
                from!=null && (from<0 || from>=until || until>pair.current().duration())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        if (products(pair).stream().noneMatch(p -> p.sku().equals(selection.sku()))) throw missing();
    }

    @GetMapping("/investigation")
    @Transactional
    InvestigationResult investigate(@PathVariable UUID company, @PathVariable UUID store,
                                    @RequestParam UUID current, @RequestParam UUID baseline,
                                    @RequestParam(required=false) String sku, Principal user, HttpSession session) {
        var selection = sku==null ? null : new InquiryFrames.Selection(sku,null,null);
        return investigate(company,store,current,baseline,selection,user,session);
    }

    InvestigationResult investigate(UUID company, UUID store, UUID current, UUID baseline,
                                    InquiryFrames.Selection selection, Principal user, HttpSession session) {
        String sku = selection==null ? null : selection.sku();
        var pair = publications.read(company,store,current,baseline,user,session);
        var now = pair.current();
        var then = pair.baseline();
        var products = products(pair);
        if (sku != null && products.stream().noneMatch(p -> p.sku().equals(sku))) throw missing();
        var selected = sku == null && !products.isEmpty() ? products.getFirst().sku() : sku;
        var timeline = selected == null ? new Timeline(List.of(),"商品行缺失或没有可分配商品") :
            timeline(pair,selected,selection==null ? null : selection.from(),selection==null ? null : selection.until());
        return new InvestigationResult(now.stale() || then.stale(), change(pair,"paid_fen"),
            change(pair,"refund_fen"),pending(now),pending(then),products,selected,timeline.segments(),timeline.gap());
    }

    private static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND);
    }

    private static String change(Pair pair, String key) {
        return Overview.yuan(pair.current().result().get(key).bigIntegerValue()
            .subtract(pair.baseline().result().get(key).bigIntegerValue()));
    }

    private static String pending(Window window) {
        var amount = BigInteger.ZERO;
        for (var entry : window.result().get("pending")) {
            amount = amount.add(entry.get("window_fen").bigIntegerValue());
        }
        return Overview.yuan(amount);
    }

    private static Sales sales(Window window, String sku) {
        var p = window.result().get("products").path(sku);
        if (p.isMissingNode()) return new Sales("0.00","0",0);
        return new Sales(Overview.yuan(p.get("paid_fen").bigIntegerValue()),
            p.get("units").bigIntegerValue().toString(),p.get("orders").longValue());
    }

    private List<Product> products(Pair pair) {
        var a = pair.current();
        var b = pair.baseline();
        if (a.result().get("products").isNull() || b.result().get("products").isNull()) return List.of();
        var products = new ArrayList<Product>();
        db.sql("""
            select sku,string_agg(distinct name,' / ' order by name),
                   string_agg(distinct category,' / ' order by category)
            from tw.version_event where version_id in (:versions) and kind='line'
            group by sku order by sku
            """).param("versions",List.of(a.id(),b.id())).query(rs -> {
                String sku = rs.getString(1);
                var now = sales(a,sku);
                var then = sales(b,sku);
                if (now.orders()+then.orders()>0) {
                    products.add(new Product(sku,rs.getString(2),rs.getString(3),now,then,
                        new BigDecimal(now.paid()).subtract(new BigDecimal(then.paid())).toPlainString()));
                }
            });
        products.sort(Comparator.comparing(p -> new BigDecimal(p.change()).abs(),Comparator.reverseOrder()));
        return products;
    }

    record Timeline(List<Segment> segments, String gap) {}

    private Timeline timeline(Pair pair, String sku, Integer from, Integer until) {
        var a = pair.current();
        var b = pair.baseline();
        var stock = new TreeMap<Integer,String>();
        stock.put(0,"未知");
        String gap = "缺少完整库存变动，无法判断连续缺货";
        if (a.result().path("sources").path("inventory").path("posted").asBoolean(false)) {
            db.sql("""
                with observations as (
                    select e.occurred_at,e.units,e.on_sale,c.delivery_id is not null as continuous
                    from tw.version_event e left join tw.continuous_inventory c using(tenant_id,delivery_id)
                    where e.version_id=:version and e.kind='inventory' and e.sku=:sku
                ), inventory as (
                    select occurred_at,units,on_sale from observations
                    where not exists (select from observations where not continuous)
                      and exists (select from observations where occurred_at=:start)
                )
                select * from inventory
                union
                select c.effective_at,i.units,v.on_sale from tw.catalog_transition c
                join tw.sku_version v using(tenant_id,sku_id,effective_at)
                join tw.sku s using(tenant_id,sku_id)
                join lateral (select units from inventory where occurred_at<=c.effective_at
                              order by occurred_at desc limit 1) i on true
                where c.version_id=:version and s.code=:sku
                order by 1
                """).param("version",a.id()).param("sku",sku)
                    .param("start",a.start().atZone(Overview.ZONE).toOffsetDateTime()).query(rs -> {
                    int offset = Math.toIntExact(rs.getTimestamp(1).toInstant().getEpochSecond()-a.start().getEpochSecond());
                    Boolean offered = rs.getObject(3,Boolean.class);
                    String state = offered==null ? "未知" : !offered ? "下架" : rs.getLong(2)==0 ? "缺货" : "有货";
                    if (!state.equals(stock.floorEntry(offset).getValue())) stock.put(offset,state);
                });
            if (!stock.containsValue("未知")) gap = null;
        }
        // Add the same cut points to both weeks; inherit stock from the last known change.
        if (from!=null) stock.put(from,stock.floorEntry(from).getValue());
        var points = new TreeMap<>(stock);
        if (until!=null) points.put(until,"");
        points.put(a.duration(),"");
        var segments = new ArrayList<Segment>();
        var current = counts(a,sku,points);
        var baseline = counts(b,sku,points);
        if (current == null || baseline == null) return new Timeline(List.of(),"多笔支付时刻不同，无法拆分商品时段");
        for (var entry : stock.entrySet()) {
            var start = entry.getKey();
            if (from!=null && (start<from || start>=until)) continue;
            var now = current.getOrDefault(start,BigInteger.ZERO);
            var then = baseline.getOrDefault(start,BigInteger.ZERO);
            segments.add(new Segment(start,points.higherKey(start),entry.getValue(),
                now.toString(),then.toString(),now.subtract(then).toString()));
        }
        return new Timeline(segments,gap);
    }

    private static final String PENDING = """
        with pending as (
            select p->>'order' as order_id, (p->>'order_fen')::numeric as full_amount
            from tw.metric_version m, jsonb_array_elements(m.result->'pending') p
            where version_id=:version
        )
        """;

    private Map<Integer,BigInteger> counts(Window window, String sku, TreeMap<Integer,String> points) {
        var counts = new HashMap<Integer,BigInteger>();
        db.sql(PENDING + """
            select sale_at,sum(units) from tw.version_event e left join pending p using(order_id)
            where e.version_id=:version and kind='line' and sku=:sku and p.order_id is null
            group by sale_at
            """).param("version",window.id()).param("sku",sku).query(rs -> {
                var sale = rs.getTimestamp(1);
                int bucket = sale == null ? -1 : points.floorKey(Math.toIntExact(
                    sale.toInstant().getEpochSecond()-window.start().getEpochSecond()));
                counts.merge(bucket,rs.getBigDecimal(2).toBigIntegerExact(),BigInteger::add);
            });
        return counts.containsKey(-1) ? null : counts;
    }

    enum Kind { payment, refund, line, inventory }
    record Event(String key, String order, Instant at, String amount, String sku, String units,
                 UUID delivery, int revision, Instant original, String pendingTotal) {}
    record Page(List<Event> events, boolean more, boolean stale) {}

    @GetMapping("/events")
    @Transactional
    Page events(@PathVariable UUID company, @PathVariable UUID store, Principal user, HttpSession session,
                @RequestParam UUID current, @RequestParam UUID baseline, @RequestParam Kind kind,
                @RequestParam(defaultValue="false") boolean prior, @RequestParam(defaultValue="0") int page,
                @RequestParam(required=false) String sku, @RequestParam(defaultValue="0") int from,
                @RequestParam(required=false) Integer until) {
        var pair = publications.read(company,store,current,baseline,user,session);
        var window = prior ? pair.baseline() : pair.current();
        int end = until==null ? window.duration() : until;
        boolean product = kind==Kind.inventory || kind==Kind.line;
        if (page<0 || from<0 || from>=end || end>window.duration() || product!=(sku!=null)
                || product && !sku.matches("[A-Za-z0-9_-]{1,80}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        String at = kind==Kind.line ? "e.sale_at" : "e.occurred_at";
        String filter = product ? " and e.sku=:sku" : "";
        if (kind == Kind.line) filter += " and p.order_id is null";
        var query = db.sql(PENDING + """
            select e.event_key,e.order_id,%1$s,e.amount_fen,e.sku,e.units,e.delivery_id,e.revision,e.sale_at,
                   p.full_amount
            from tw.version_event e left join pending p using(order_id)
            where e.version_id=:version and e.kind=:kind and %1$s >= :start and %1$s < :end %2$s
            order by %1$s,e.event_key limit 21 offset :skip
            """.formatted(at,filter))
            .param("version",window.id()).param("kind",kind.name()).param("skip",20L*page)
            .param("start",window.start().plusSeconds(from).atZone(Overview.ZONE).toOffsetDateTime())
            .param("end",window.start().plusSeconds(end).atZone(Overview.ZONE).toOffsetDateTime());
        if (product) query.param("sku",sku);
        var events = query.query((rs,i) -> new Event(rs.getString(1),rs.getString(2),rs.getTimestamp(3).toInstant(),
            rs.getBigDecimal(4)==null ? null : Overview.yuan(rs.getBigDecimal(4).toBigIntegerExact()),
            rs.getString(5),rs.getString(6),rs.getObject(7,UUID.class),rs.getInt(8),
            kind==Kind.refund && rs.getTimestamp(9)!=null ? rs.getTimestamp(9).toInstant() : null,
            kind==Kind.payment && rs.getBigDecimal(10)!=null ?
                Overview.yuan(rs.getBigDecimal(10).toBigIntegerExact()) : null)).list();
        return new Page(events.stream().limit(20).toList(),events.size()>20,window.stale());
    }
}
