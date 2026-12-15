package io.tillweave.reports;

import io.tillweave.identity.TenantAccess;
import io.tillweave.identity.TenantAccess.Store;
import io.tillweave.reports.PeriodTotals.*;
import jakarta.servlet.http.HttpSession;
import java.math.BigInteger;
import java.security.Principal;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/companies/{company}/periods")
class PeriodReports {
    private final TenantAccess access;
    private final DailyCoverage coverage;
    private final JdbcClient db;
    private final PeriodFrames frames;
    private final RegionRankings regions;
    private static final int PAGE_SIZE = 20;

    PeriodReports(TenantAccess access, DailyCoverage coverage, JdbcClient db, PeriodFrames frames, RegionRankings regions) {
        this.access = access;
        this.coverage = coverage;
        this.db = db;
        this.frames = frames;
        this.regions = regions;
    }

    enum Period { DAY, WEEK, MONTH }
    record Range(LocalDate start, LocalDate end, LocalDate cutoff) {
        static Range of(Period period, LocalDate day, LocalDate today) {
            if (day.getYear()<2 || day.getYear()>9999) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
            LocalDate start = switch (period) {
                case DAY -> day;
                case WEEK -> day.with(DayOfWeek.MONDAY);
                case MONTH -> day.withDayOfMonth(1);
            };
            LocalDate end = switch (period) {
                case DAY -> day;
                case WEEK -> start.plusDays(6);
                case MONTH -> day.withDayOfMonth(day.lengthOfMonth());
            };
            if (start.getYear()<2 || end.getYear()>9999) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
            var latest = period==Period.DAY ? today : today.minusDays(1);
            return new Range(start,end,latest.isBefore(start) ? null : latest.isAfter(end) ? end : latest);
        }
    }
    record StoreResult(Store store, Summary summary) {}
    record Report(UUID trace, Instant generated, LocalDate today, Period period, LocalDate start, LocalDate end,
                  LocalDate cutoff, List<Store> authorized, Summary total, List<StoreResult> stores,
                  List<RegionRankings.Row> regions, boolean canExport, int definition, String zone) {}
    record CalendarDay(LocalDate day, DailyCoverage.Region region, DailyCoverage.Status status,
                       String net, String target, Integer targetRevision, boolean conflict) {
        static CalendarDay of(RatedDay row) {
            var d = row.data();
            return new CalendarDay(d.day(),d.region(),d.status(),d.netFen()==null?null:Overview.yuan(d.netFen()),
                row.targetFen()==null?null:Overview.yuan(row.targetFen()),row.targetRevision(),row.conflict());
        }
    }
    record Calendar(int page, int pages, List<CalendarDay> days) {}
    private record Key(UUID store, LocalDate day) {}
    private record Target(BigInteger amount, int revision) {}

    @GetMapping
    @Transactional(isolation=Isolation.REPEATABLE_READ)
    Report report(@PathVariable UUID company, Principal user, HttpSession session, @RequestParam Period period,
                  @RequestParam(required=false) LocalDate day, @RequestParam(required=false) UUID store) {
        var actor = access.current(session,user,company);
        actor.require("HQ","REGION","ANALYST","MANAGER");
        var allowed = access.stores(actor);
        var selected = allowed.stream().filter(s -> store==null || s.id().equals(store)).toList();
        if (store!=null && selected.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        var generated = db.sql("select current_timestamp").query((rs,i) -> rs.getTimestamp(1).toInstant()).single();
        var today = generated.atZone(Overview.ZONE).toLocalDate();
        var range = Range.of(period,day==null?today:day,today);
        if (selected.size()*(ChronoUnit.DAYS.between(range.start(),range.end())+1)>3100)
            throw new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE);

        var grouped = read(selected,range).stream().collect(Collectors.groupingBy(d -> d.data().store()));
        var days = selected.stream().flatMap(s -> grouped.get(s).stream()).toList();
        var rows = selected.stream().map(s -> new StoreResult(s,
            PeriodTotals.summarize(grouped.get(s),range.cutoff(),today))).toList();
        var report = new Report(UUID.randomUUID(),generated,today,period,range.start(),range.end(),range.cutoff(),
            allowed,PeriodTotals.summarize(days,range.cutoff(),today),rows,
            actor.role().equals("MANAGER") ? List.of() : regions.read(days,range,today),
            actor.canExport() && !selected.isEmpty(),Overview.DEFINITION,Overview.ZONE.getId());
        frames.save(company,actor,report,days);
        return report;
    }

    private List<RatedDay> read(List<Store> selected, Range range) {
        if (selected.isEmpty()) return List.of();
        var targets = db.sql("""
            select distinct on (store_id,business_date) store_id,business_date,amount_fen,revision
            from tw.daily_target where store_id in (:ids) and business_date between :first and :last
            order by store_id,business_date,revision desc
            """).param("ids",selected.stream().map(Store::id).toList())
            .param("first",range.start()).param("last",range.end()).query(rs -> {
                var values = new HashMap<Key,Target>();
                while (rs.next()) values.put(new Key(rs.getObject(1,UUID.class),rs.getObject(2,LocalDate.class)),
                    new Target(BigInteger.valueOf(rs.getLong(3)),rs.getInt(4)));
                return values;
            });
        return coverage.read(selected,range.start(),range.end()).stream().map(day -> {
            var t = targets.get(new Key(day.store().id(),day.day()));
            return new RatedDay(day,t==null?null:t.amount(),t==null?null:t.revision());
        }).toList();
    }

    private PeriodFrames.Frame frame(UUID company, UUID trace, Principal user, HttpSession session) {
        var actor = access.current(session,user,company);
        actor.require("HQ","REGION","ANALYST","MANAGER");
        return frames.read(trace,company,actor,access.stores(actor));
    }

    @GetMapping("/{trace}/stores/{store}")
    @Transactional
    Calendar calendar(@PathVariable UUID company, @PathVariable UUID trace, @PathVariable UUID store,
                      @RequestParam(defaultValue="0") int page, Principal user, HttpSession session) {
        var rows = frame(company,trace,user,session).days(store);
        int pages = Math.ceilDiv(rows.size(),PAGE_SIZE);
        if (page<0 || page>=pages) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return new Calendar(page,pages,rows.stream().skip((long)page*PAGE_SIZE).limit(PAGE_SIZE)
            .map(CalendarDay::of).toList());
    }

    @GetMapping("/{trace}/stores/{store}/days/{day}")
    @Transactional
    DailyReports.Details detail(@PathVariable UUID company, @PathVariable UUID trace, @PathVariable UUID store,
                                @PathVariable LocalDate day, Principal user, HttpSession session) {
        var frame = frame(company,trace,user,session);
        if (day.isAfter(frame.report().today())) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return frame.days(store).stream().map(RatedDay::data)
            .filter(d -> d.day().equals(day)).findFirst().map(DailyReports.Details::of)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    @ExceptionHandler(PessimisticLockingFailureException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    void concurrentChange() {}
}
