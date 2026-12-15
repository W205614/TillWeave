package io.tillweave.reports;

import io.tillweave.identity.TenantAccess;
import io.tillweave.identity.TenantAccess.Store;
import jakarta.servlet.http.HttpSession;
import java.math.BigDecimal;
import java.security.Principal;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

@RestController
@RequestMapping("/api/companies/{company}/targets")
@Transactional
class DailyTargets {
    private static final int MAX_CELLS = 1000;
    private final TenantAccess access;
    private final JdbcClient db;
    private final JsonMapper json;

    DailyTargets(TenantAccess access, JdbcClient db, JsonMapper json) {
        this.access = access;
        this.db = db;
        this.json = json;
    }

    private TenantAccess.Member publisher(HttpSession session, Principal user, UUID company) {
        var actor = access.current(session,user,company);
        actor.require("HQ");
        if (!actor.canPublishTargets()) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return actor;
    }

    private List<Store> authorize(TenantAccess.Member actor, Set<UUID> ids) {
        var allowed = access.stores(actor);
        if (allowed.stream().filter(s -> ids.contains(s.id())).count()!=ids.size()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return allowed;
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST);
    }

    record Cell(UUID store, LocalDate day, String status, int revision, String amount) {}
    record Plan(LocalDate today, List<Store> authorized, List<Cell> cells) {}

    record Selection(Set<UUID> stores, LocalDate start, LocalDate end) {}

    @PostMapping("/plan")
    Plan plan(@PathVariable UUID company, Principal user, HttpSession session, @RequestBody Selection input) {
        var actor = publisher(session,user,company);
        var ids = input.stores();
        var start = input.start();
        var end = input.end();
        if (ids==null || ids.isEmpty() || ids.contains(null) || (start==null)!=(end==null)) throw invalid();
        var allowed = authorize(actor,ids);
        var today = db.sql("select (statement_timestamp() at time zone 'Asia/Shanghai')::date")
            .query(LocalDate.class).single();
        var first = start==null ? today.plusDays(1) : start;
        long days = end==null ? 1 : end.toEpochDay()-first.toEpochDay()+1;
        if (first.getYear()<1 || end!=null && end.getYear()>9999 || days<1 || days*ids.size()>MAX_CELLS) {
            throw invalid();
        }
        var cells = db.sql("""
            with days as (select cast(:first as date)+n as day from generate_series(0,:last) n)
            select s.store_id,d.day,case
                  when s.statistics_start is null then 'unknown_start'
                  when d.day<s.statistics_start then 'before_start'
                  when c.revision is null then 'unknown_calendar'
                  when isempty(c.open_hours) and t.revision is not null then 'conflict'
                  when isempty(c.open_hours) then 'closed'
                  when d.day<=:today then 'locked' else 'editable' end,
                  coalesce(t.revision,0),t.amount_fen
            from tw.store s cross join days d
            left join tw.calendar_day c on c.tenant_id=s.tenant_id and c.store_id=s.store_id and c.business_date=d.day
            left join lateral (
                select revision,amount_fen from tw.daily_target
                where store_id=s.store_id and business_date=d.day order by revision desc limit 1
            ) t on true
            where s.store_id in (:ids) order by s.code,d.day
            """).param("first",first).param("last",(int)days-1).param("today",today).param("ids",ids)
            .query((rs,i) -> new Cell(rs.getObject(1,UUID.class),rs.getObject(2,LocalDate.class),rs.getString(3),
                rs.getInt(4),rs.getString(5)==null ? null : rs.getBigDecimal(5).movePointLeft(2).toPlainString())).list();
        return new Plan(today,allowed,cells);
    }

    record Version(int revision, String amount, UUID publisher, String login, Instant published, String reason) {}

    record History(List<Store> authorized, List<Version> versions) {}

    @GetMapping("/{store}/{day}")
    History history(@PathVariable UUID company, Principal user, HttpSession session,
                    @PathVariable UUID store, @PathVariable LocalDate day, @RequestParam(defaultValue="0") int page) {
        var allowed = authorize(publisher(session,user,company),Set.of(store));
        if (page<0 || day.getYear()<1 || day.getYear()>9999) throw invalid();
        var versions = db.sql("""
            select t.revision,t.amount_fen,t.published_by,m.login,t.published_at,t.reason
            from tw.daily_target t left join tw.member_logins() m on m.account_id=t.published_by
            where t.store_id=? and t.business_date=? order by t.revision desc limit 21 offset ?
            """).params(store,day,20L*page).query((rs,i) -> new Version(rs.getInt(1),
                rs.getBigDecimal(2).movePointLeft(2).toPlainString(),rs.getObject(3,UUID.class),rs.getString(4),
                rs.getTimestamp(5).toInstant(),rs.getString(6))).list();
        return new History(allowed,versions);
    }

    record Edit(UUID store, LocalDate day, Integer revision, String amount) {}
    record Batch(String reason, List<Edit> cells) {}
    record Item(UUID store, LocalDate day, int revision, long fen) {}
    record Publication(UUID requestId, long count) {}

    private static long amount(String value) {
        if (value==null || !value.matches("[0-9]{1,17}([.][0-9]{1,2})?")) throw invalid();
        try {
            long fen = new BigDecimal(value).movePointRight(2).longValueExact();
            if (fen<=0) throw invalid();
            return fen;
        } catch (ArithmeticException outOfRange) {
            throw invalid();
        }
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    Publication publish(@PathVariable UUID company, Principal user, HttpSession session,
                        @RequestParam UUID requestId, @RequestBody Batch batch) {
        var actor = publisher(session,user,company);
        if (batch.reason()==null || batch.reason().isBlank() || batch.reason().length()>500
                || batch.reason().indexOf(0)>=0 || batch.cells()==null || batch.cells().isEmpty()
                || batch.cells().size()>MAX_CELLS) throw invalid();
        var dates = new HashMap<UUID,Set<LocalDate>>();
        var items = new ArrayList<Item>();
        for (var row : batch.cells()) {
            if (row==null || row.store()==null || row.day()==null || row.revision()==null
                    || row.day().getYear()<1 || row.day().getYear()>9999 || row.revision()<0
                    || row.revision()==Integer.MAX_VALUE
                    || !dates.computeIfAbsent(row.store(),key -> new HashSet<>()).add(row.day())) throw invalid();
            items.add(new Item(row.store(),row.day(),row.revision(),amount(row.amount())));
        }
        authorize(actor,dates.keySet());
        items.sort(Comparator.comparing(Item::store).thenComparing(Item::day));
        String rows = json.writeValueAsString(items);
        String reason = batch.reason().strip();
        var result = access.change(actor.id(),"TARGETS_PUBLISHED",requestId,rows+":"+reason,() -> {
            // Calendar edits take a shared store lock. Lock every store in order, then re-read under those locks.
            var locked = db.sql("""
                select s.store_id from tw.store s join tw.region r using(tenant_id,region_id)
                where s.store_id in (:ids) and s.active and r.active order by s.store_id
                for update of s for share of r
                """).param("ids",dates.keySet()).query(UUID.class).list();
            if (locked.size()!=dates.size()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
            int count = insert(rows,actor.id(),reason,requestId);
            if (count!=items.size()) throw new ResponseStatusException(HttpStatus.CONFLICT);
            return new TenantAccess.Receipt(requestId,count);
        });
        return new Publication(result.target(),result.version());
    }

    private int insert(String rows, UUID actor, String reason, UUID request) {
        try {
            return db.sql("""
                insert into tw.daily_target(tenant_id,store_id,business_date,revision,amount_fen,
                                            published_by,reason,request_id)
                select s.tenant_id,x.store,x.day,x.revision+1,x.fen,?,?,?
                from jsonb_to_recordset(?::jsonb) as x(store uuid,day date,revision integer,fen bigint)
                join tw.store s on s.store_id=x.store
                join tw.calendar_day c on c.tenant_id=s.tenant_id and c.store_id=s.store_id and c.business_date=x.day
                where x.day>=s.statistics_start and not isempty(c.open_hours)
                  and x.revision=coalesce((select max(revision) from tw.daily_target
                                           where store_id=x.store and business_date=x.day),0)
                order by x.store,x.day on conflict do nothing
                """).params(actor,reason,request,rows).update();
        } catch (DataIntegrityViolationException e) {
            // The database compares the target date with the timestamp assigned to each inserted row.
            if (e.getMostSpecificCause() instanceof SQLException sql && "23514".equals(sql.getSQLState())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT);
            }
            throw e;
        }
    }
}
