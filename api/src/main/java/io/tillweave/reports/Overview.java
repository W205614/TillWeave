package io.tillweave.reports;

import io.tillweave.identity.TenantAccess;
import io.tillweave.identity.TenantAccess.Store;
import jakarta.servlet.http.HttpSession;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.security.Principal;
import java.time.*;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@RestController
@RequestMapping("/api/companies/{company}")
class Overview {
    static final int DEFINITION = 3;
    static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private final JdbcClient db;
    private final TenantAccess access;
    private final JsonMapper json;
    private final Exports.Snapshots snapshots;
    private final InquiryFrames frames;

    Overview(JdbcClient db, TenantAccess access, JsonMapper json, Exports.Snapshots snapshots, InquiryFrames frames) {
        this.db = db;
        this.access = access;
        this.json = json;
        this.snapshots = snapshots;
        this.frames = frames;
    }

    record Amounts(String paid, String refund, String net, long orders, String ticket) {
        static Amounts of(BigInteger paid, BigInteger refund, long orders) {
            var sales = new BigDecimal(paid, 2);
            return new Amounts(sales.toPlainString(), yuan(refund), yuan(paid.subtract(refund)), orders,
                orders == 0 ? null : sales.divide(BigDecimal.valueOf(orders),2,RoundingMode.HALF_UP).toPlainString());
        }
    }

    record Period(UUID version, Instant published, List<String> exclusions, int received,
                  int expected, String coverage, Amounts amounts, List<String> cumulative) {}
    record Alert(UUID id, int revision, String conclusion, String status, String owner, int version) {}
    record Row(Store store, Period current, Period baseline, String difference, Alert alert) {}
    enum Phase { scheduled, ongoing, ended }
    record Report(UUID trace, Instant refreshed, int definition, String currency, String zone,
                  LocalDate day, LocalDate baselineDay, String source, LocalTime start, LocalTime end, Phase phase,
                  List<Store> authorized, List<Row> rows, int comparable, Amounts current, Amounts baseline,
                  String difference, String percent, List<String> currentTrend, List<String> baselineTrend,
                  boolean canExport, boolean overLimit) {}

    static String yuan(BigInteger fen) {
        return new BigDecimal(fen, 2).toPlainString();
    }

    private static String coverage(JsonNode result) {
        var states = new StringJoiner("、");
        var sources = result.path("sources");
        for (String key : List.of("payment","refund","line","inventory")) {
            String label = switch (key) {
                case "payment" -> "订单";
                case "refund" -> "退款";
                case "line" -> "商品行";
                default -> "库存";
            };
            var part = sources.path(key);
            if (part.isMissingNode()) {
                states.add(label+(key.equals("inventory") ? "未接入" : "未交"));
                continue;
            }
            int received = part.get("received").asInt();
            int expected = part.get("expected").asInt();
            if (received<expected) states.add(label+"仅到 "+received+"/"+expected);
            else if (!part.get("posted").asBoolean()) states.add(label+"齐片待入账");
            else if (key.equals("refund") && result.path("refund_fen").asLong(-1)==0
                    || key.equals("payment") && result.path("orders").asLong(-1)==0) {
                states.add(label+"已确认零笔");
            } else states.add(label+"已入账");
        }
        return states.toString();
    }

    private Period period(UUID version, Instant published, boolean stale, String result) {
        var data = json.readTree(result);
        var reasons = new ArrayList<String>();
        if (stale) reasons.add("stale");
        data.get("exclusions").forEach(reason -> reasons.add(reason.asString()));
        var payment = data.path("sources").path("payment");
        var series = new ArrayList<String>();
        Amounts amounts = null;
        if (!data.get("net_fen").isNull()) {
            amounts = Amounts.of(data.get("paid_fen").bigIntegerValue(),
                data.get("refund_fen").bigIntegerValue(), data.get("orders").longValue());
            var sum = BigInteger.ZERO;
            series.add(yuan(sum));
            for (var point : data.get("net_10m")) {
                sum = sum.add(point.bigIntegerValue());
                series.add(yuan(sum));
            }
        }
        return new Period(version,published,reasons,payment.path("received").asInt(0),
            payment.path("expected").asInt(0),coverage(data),amounts,series);
    }

    private static BigInteger fen(String value) {
        return new BigDecimal(value).movePointRight(2).toBigIntegerExact();
    }

    static Amounts total(List<Amounts> amounts) {
        var paid = BigInteger.ZERO;
        var refund = BigInteger.ZERO;
        long orders = 0;
        for (var amount : amounts) {
            paid = paid.add(fen(amount.paid()));
            refund = refund.add(fen(amount.refund()));
            orders += amount.orders();
        }
        return Amounts.of(paid,refund,orders);
    }

    private static List<String> trend(List<Period> periods) {
        var series = new ArrayList<String>();
        for (int i = 0; i < periods.getFirst().cumulative().size(); i++) {
            var sum = BigInteger.ZERO;
            for (var period : periods) sum = sum.add(fen(period.cumulative().get(i)));
            series.add(yuan(sum));
        }
        return series;
    }

    private static boolean comparable(Period p) {
        return p != null && p.exclusions().isEmpty();
    }

    static OffsetDateTime windowEnd(LocalDate day, LocalTime end) {
        return (end.equals(LocalTime.MIDNIGHT) ? day.plusDays(1) : day).atTime(end).atZone(ZONE).toOffsetDateTime();
    }

    private TenantAccess.Member authorize(UUID company, Principal user, HttpSession session) {
        var actor = access.current(session,user,company);
        actor.require("HQ","REGION","MANAGER","ANALYST");
        return actor;
    }

    private List<Store> select(List<Store> allowed, UUID store) {
        if (store==null) return allowed;
        var selected = allowed.stream().filter(s -> s.id().equals(store)).toList();
        if (selected.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return selected;
    }

    record Published(String source, LocalDate day, LocalTime start, LocalTime end, int stores) {}
    record Directory(LocalDate today, List<Store> authorized, List<Published> windows, boolean more) {}

    @GetMapping("/overview/windows")
    @Transactional
    Directory windows(@PathVariable UUID company, Principal user, HttpSession session,
                      @RequestParam(required=false) LocalDate day, @RequestParam(required=false) UUID store,
                      @RequestParam(defaultValue="") String q, @RequestParam(defaultValue="0") int page) {
        var allowed = access.stores(authorize(company,user,session));
        if (page<0 || !q.matches("[A-Za-z0-9_-]{0,80}") ||
                day!=null && (day.getYear()<2 || day.getYear()>9999)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        var ids = select(allowed,store).stream().map(Store::id).toList();
        var now = ZonedDateTime.now(ZONE);
        var today = now.toLocalDate();
        if (ids.isEmpty()) return new Directory(today,allowed,List.of(),false);
        var date = day==null ? today : day;
        // Multiple revisions of a window count as one publication per authorized store.
        var windows = db.sql("""
            select source,starts_at,ends_at,count(distinct store_id) as stores
            from tw.metric_version
            where store_id in (:ids) and definition=:definition and strpos(source,:q)>0
              and (:history or starts_at>=:first) and starts_at<:until
            group by source,starts_at,ends_at
            order by (starts_at at time zone 'Asia/Shanghai')::date desc,
                     (ends_at<=:now) desc,stores desc,starts_at desc,ends_at desc,source
            limit 21 offset :skip
            """).param("ids",ids).param("definition",DEFINITION).param("q",q)
            .param("history",day==null).param("first",date.atStartOfDay(ZONE).toOffsetDateTime())
            .param("until",date.plusDays(1).atStartOfDay(ZONE).toOffsetDateTime())
            .param("now",now.toOffsetDateTime()).param("skip",20L*page)
            .query((rs,i) -> {
                var start = rs.getTimestamp(2).toInstant().atZone(ZONE);
                var end = rs.getTimestamp(3).toInstant().atZone(ZONE);
                return new Published(rs.getString(1),start.toLocalDate(),start.toLocalTime(),end.toLocalTime(),rs.getInt(4));
            }).list();
        return new Directory(today,allowed,windows.stream().limit(20).toList(),windows.size()>20);
    }

    @GetMapping("/overview")
    @Transactional
    Report overview(@PathVariable UUID company, Principal user, HttpSession session,
                    @RequestParam(required=false) LocalDate day,
                    @RequestParam(required=false) UUID store,
                    @RequestParam(defaultValue="demo") String source,
                    @RequestParam(defaultValue="18:00") LocalTime start,
                    @RequestParam(defaultValue="20:00") LocalTime end) {
        var actor = authorize(company,user,session);
        if (!source.matches("[A-Za-z0-9_-]{1,80}")
                || (!end.equals(LocalTime.MIDNIGHT) && !start.isBefore(end))
                || start.getNano()!=0 || end.getNano()!=0
                || day != null && (day.getYear()<2 || day.getYear()>9999)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        var allowed = access.stores(actor);
        var stores = select(allowed,store);
        var ids = stores.stream().map(Store::id).toList();
        if (day == null && !ids.isEmpty()) {
            day = db.sql("""
                select (starts_at at time zone 'Asia/Shanghai')::date from tw.metric_version
                where store_id in (:ids) and source=:source and definition=:definition
                  and (starts_at at time zone 'Asia/Shanghai')::time=:start
                  and (ends_at at time zone 'Asia/Shanghai')::time=:end
                order by starts_at desc limit 1
                """).param("ids",ids).param("source",source).param("definition",DEFINITION)
                .param("start",start).param("end",end).query(LocalDate.class).optional().orElse(null);
        }
        var refreshed = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        if (day == null) day = refreshed.atZone(ZONE).toLocalDate();
        var begins = day.atTime(start).atZone(ZONE).toOffsetDateTime();
        var ends = windowEnd(day,end);
        var phase = refreshed.isBefore(begins.toInstant()) ? Phase.scheduled :
            refreshed.isBefore(ends.toInstant()) ? Phase.ongoing : Phase.ended;
        var prior = day.minusWeeks(1);
        var current = new HashMap<UUID,Period>();
        var baseline = new HashMap<UUID,Period>();
        var alerts = new HashMap<UUID,Alert>();
        if (!ids.isEmpty()) {
            db.sql("""
                select store_id, starts_at=:start, version_id,published_at,stale,
                       result - '{pending,products,deliveries}'::text[], d.alert_id,d.revision,d.conclusion,
                       coalesce(h.status,'OPEN'),
                       case when h.owner_id is not null then
                           (select login from tw.participants(d.alert_id) where id=h.owner_id) end,coalesce(h.version,0)
                from tw.latest_metric m
                left join tw.latest_decline d using(tenant_id,store_id,source,starts_at,ends_at)
                left join lateral (
                    select status,owner_id,version from tw.handling where alert_id=d.alert_id order by version desc limit 1
                ) h on true
                where store_id in (:ids) and source=:source and definition=:definition
                  and ends_at<=:refreshed
                  and ((starts_at=:start and ends_at=:end) or (starts_at=:prior and ends_at=:priorEnd))
                """).param("ids",ids).param("source",source).param("definition",DEFINITION)
                .param("start",begins).param("end",ends).param("refreshed",refreshed.atOffset(ZoneOffset.UTC))
                .param("prior",prior.atTime(start).atZone(ZONE).toOffsetDateTime())
                .param("priorEnd",windowEnd(prior,end))
                .query(rs -> {
                    var map = rs.getBoolean(2) ? current : baseline;
                    if (rs.getBoolean(2) && rs.getObject(7) != null) {
                        alerts.put(rs.getObject(1,UUID.class),new Alert(rs.getObject(7,UUID.class),
                            rs.getInt(8),rs.getString(9),rs.getString(10),rs.getString(11),rs.getInt(12)));
                    }
                    map.put(rs.getObject(1,UUID.class),period(rs.getObject(3,UUID.class),
                        rs.getTimestamp(4).toInstant(),rs.getBoolean(5),rs.getString(6)));
                });
        }
        var rows = new ArrayList<Row>();
        for (var location : stores) {
            var a = current.get(location.id());
            var b = baseline.get(location.id());
            var diff = comparable(a) && comparable(b) ?
                yuan(fen(a.amounts().net()).subtract(fen(b.amounts().net()))) : null;
            rows.add(new Row(location,a,b,diff,alerts.get(location.id())));
        }
        rows.sort(Comparator.comparing(r -> r.difference()==null ? null : fen(r.difference()).abs(),
            Comparator.nullsLast(Comparator.reverseOrder())));
        var matched = rows.stream().filter(r -> r.difference()!=null).toList();
        var now = matched.stream().map(Row::current).toList();
        var then = matched.stream().map(Row::baseline).toList();
        var a = now.isEmpty() ? null : total(now.stream().map(Period::amounts).toList());
        var b = then.isEmpty() ? null : total(then.stream().map(Period::amounts).toList());
        var change = a == null ? null : fen(a.net()).subtract(fen(b.net()));
        var percent = b == null || fen(b.net()).signum()<=0 ? null :
            new BigDecimal(change).movePointRight(2).divide(new BigDecimal(fen(b.net())),2,RoundingMode.HALF_UP);
        boolean overLimit = actor.canExport() && !rows.isEmpty() && !snapshots.accepts(rows.size());
        var report = new Report(UUID.randomUUID(),refreshed,DEFINITION,"CNY",ZONE.getId(),day,prior,
            source,start,end,phase,allowed,rows,matched.size(),a,b,change==null ? null : yuan(change),
            percent==null ? null : percent.toPlainString(),
            a==null ? List.of() : trend(now), b==null ? List.of() : trend(then),
            actor.canExport() && !rows.isEmpty() && !overLimit,overLimit);
        if (phase==Phase.ended) frames.capture(company,actor.id(),report);
        if (report.canExport()) snapshots.save(company,actor.id(),report);
        return report;
    }
}
