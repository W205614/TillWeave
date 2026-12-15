package io.tillweave.reports;

import io.tillweave.identity.TenantAccess.Store;
import java.math.BigInteger;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

@Component
class DailyCoverage {
    private final JdbcClient db;
    private final JsonMapper json;

    DailyCoverage(JdbcClient db, JsonMapper json) {
        this.db = db;
        this.json = json;
    }

    enum Status { UNKNOWN_START, BEFORE_START, NO_CALENDAR, CLOSED, CLOSED_CONFLICT, NO_SOURCE,
                  OUTSIDE, ONGOING, STALE, UNRECONCILED, OVERLAP, REVIEW, PARTIAL, COMPLETE }
    enum State { STALE, ONGOING, OUTSIDE, INCOMPLETE, UNRECONCILED, ELIGIBLE }
    record Region(UUID id, String code, String name) {}
    record Interval(Instant start, Instant end) {}
    record Window(UUID version, Instant start, Instant end, State state, boolean selected) {}
    record Day(Store store, LocalDate day, LocalDate statisticsStart, Region region, Integer calendarRevision,
               String source, Integer sourceVersion, List<Interval> expected, List<Interval> covered,
               List<Interval> gaps, Status status, List<Window> windows, Integer selectionVersion,
               BigInteger paidFen, BigInteger refundFen, BigInteger netFen) {}
    private record Candidate(UUID version, Instant start, Instant end, State state, BigInteger paid, BigInteger refund,
                             boolean equivalent, boolean included) {}
    private record Header(Store store, LocalDate day, LocalDate statisticsStart, Region region, Integer revision,
                          String source, Integer sourceVersion, List<Interval> expected,
                          boolean closedConflict, boolean outside, Instant asOf, Integer decision, int count) {}

    // Authorization and all period components share the caller's repeatable-read transaction.
    List<Day> read(List<Store> authorized, LocalDate from, LocalDate through) {
        if (authorized.isEmpty()) return List.of();
        var stores = authorized.stream().collect(Collectors.toMap(Store::id,Function.identity()));
        return db.sql("""
            with scope as (
                select s.tenant_id,s.store_id,s.statistics_start,:first::date+n as day
                from tw.store s cross join generate_series(0,:last::date-:first::date) n
                where s.store_id in (:stores)
            ), daily as materialized (
                select s.*,d.revision,r.region_id,r.code region_code,r.name region_name,p.source,p.version source_version,
                       d.open_hours,
                       (select jsonb_agg(jsonb_build_array(lower(h),upper(h)) order by lower(h))
                        from unnest(d.open_hours) h) expected,
                       c.closed_conflict,c.outside_hours
                from scope s left join tw.calendar_day d
                    on d.tenant_id=s.tenant_id and d.store_id=s.store_id and d.business_date=s.day
                left join tw.region r on r.tenant_id=s.tenant_id and r.region_id=d.region_id
                left join lateral (
                    select source,version from tw.primary_source p
                    where p.tenant_id=s.tenant_id and p.store_id=s.store_id and p.effective_date<=s.day
                    order by effective_date desc limit 1
                ) p on true
                left join tw.day_conflicts(array[:stores]::uuid[],:first,:last) c
                    on c.store_id=s.store_id and c.business_date=s.day
            ), decisions as materialized (
                select distinct on (store_id,business_date) store_id,business_date,revision,calendar_revision,
                       source_version,definition
                from tw.window_selection
                where store_id in (:stores) and business_date between :first and :last
                order by store_id,business_date,revision desc
            ), original as (
                select d.store_id,d.business_date,m.starts_at,m.ends_at,w.version_id,w.selected,
                       count(*) over (partition by d.store_id,d.business_date) total
                from decisions d join tw.window_choice w using(store_id,business_date,revision)
                join tw.metric_version m using(tenant_id,store_id,version_id)
            )
            select d.store_id,d.statistics_start,d.day,d.revision,d.region_id,d.region_code,d.region_name,d.source,
                   d.source_version,d.expected,d.closed_conflict,d.outside_hours,
                   m.starts_at,m.ends_at,m.version_id,
                   case
                     when m.stale or v.primary_version is distinct from d.source_version then 'STALE'
                     when m.ends_at>current_timestamp then 'ONGOING'
                     when m.result#>>'{sources,payment,posted}' is distinct from 'true'
                       or m.result#>>'{sources,refund,posted}' is distinct from 'true' then 'INCOMPLETE'
                     when w.version_id is null then 'UNRECONCILED'
                     when not d.open_hours @> tstzrange(m.starts_at,m.ends_at,'[)') then 'OUTSIDE'
                     when m.result->'exclusions' is distinct from '[]'::jsonb then 'UNRECONCILED'
                     else 'ELIGIBLE'
                   end state,
                   m.result->>'paid_fen' paid,m.result->>'refund_fen' refund,
                   current_timestamp as_of,u.revision decision,o.total,o.selected,
                   case when u.calendar_revision=d.revision and u.source_version=d.source_version
                            and u.definition=:definition and o.version_id is not null and not m.stale
                        then o.version_id=m.version_id or tw.same_evidence(o.version_id,m.version_id)
                        else false end equivalent
            from daily d left join tw.latest_metric m on m.tenant_id=d.tenant_id and m.store_id=d.store_id
                and m.source=d.source and m.definition=:definition
                and m.starts_at>=d.day::timestamp at time zone 'Asia/Shanghai'
                and m.starts_at<(d.day+1)::timestamp at time zone 'Asia/Shanghai'
            left join tw.metric_version v on v.tenant_id=m.tenant_id and v.version_id=m.version_id
            left join decisions u on u.store_id=d.store_id and u.business_date=d.day
            left join original o on o.store_id=d.store_id and o.business_date=d.day
                and o.starts_at=m.starts_at and o.ends_at=m.ends_at
            left join tw.reconciled_windows(array[:stores]::uuid[],:first,:last,:definition) w on w.version_id=m.version_id
            order by d.store_id,d.day,m.starts_at,m.ends_at
            """).param("first",from).param("last",through).param("stores",stores.keySet())
            .param("definition",Overview.DEFINITION).query(rs -> {
                var days = new ArrayList<Day>();
                var candidates = new ArrayList<Candidate>();
                Header header = null;
                while (rs.next()) {
                    Store store = stores.get(rs.getObject("store_id",UUID.class));
                    LocalDate day = rs.getObject("day",LocalDate.class);
                    if (header==null || !header.store().equals(store) || !header.day().equals(day)) {
                        if (header!=null) days.add(summarize(header,candidates));
                        header = header(rs,store,day);
                        candidates.clear();
                    }
                    UUID version = rs.getObject("version_id",UUID.class);
                    if (version!=null) {
                        State state = State.valueOf(rs.getString("state"));
                        candidates.add(new Candidate(version,rs.getTimestamp("starts_at").toInstant(),
                            rs.getTimestamp("ends_at").toInstant(),state,
                            state==State.ELIGIBLE ? new BigInteger(rs.getString("paid")) : null,
                            state==State.ELIGIBLE ? new BigInteger(rs.getString("refund")) : null,
                            rs.getBoolean("equivalent"),rs.getBoolean("selected")));
                    }
                }
                if (header!=null) days.add(summarize(header,candidates));
                return days;
            });
    }

    private Header header(ResultSet rs, Store store, LocalDate day) throws SQLException {
        UUID id = rs.getObject("region_id",UUID.class);
        Region region = id==null ? null : new Region(id,rs.getString("region_code"),rs.getString("region_name"));
        var expected = new ArrayList<Interval>();
        String hours = rs.getString("expected");
        if (hours!=null) for (var range : json.readTree(hours)) {
            expected.add(new Interval(Instant.parse(range.get(0).asString()),Instant.parse(range.get(1).asString())));
        }
        return new Header(store,day,rs.getObject("statistics_start",LocalDate.class),region,
            rs.getObject("revision",Integer.class),rs.getString("source"),rs.getObject("source_version",Integer.class),
            expected,rs.getBoolean("closed_conflict"),rs.getBoolean("outside_hours"),rs.getTimestamp("as_of").toInstant(),
            rs.getObject("decision",Integer.class),rs.getInt("total"));
    }

    static List<Interval> union(List<Interval> sorted) {
        var covered = new ArrayList<Interval>();
        for (var interval : sorted) {
            if (covered.isEmpty() || interval.start().isAfter(covered.getLast().end())) {
                covered.add(interval);
            } else {
                var last = covered.getLast();
                if (interval.end().isAfter(last.end())) {
                    covered.set(covered.size()-1,new Interval(last.start(),interval.end()));
                }
            }
        }
        return covered;
    }

    static List<Interval> gaps(List<Interval> expected, List<Interval> covered) {
        var gaps = new ArrayList<Interval>();
        int next = 0;
        for (var shift : expected) {
            var cursor = shift.start();
            while (next<covered.size() && covered.get(next).start().isBefore(shift.end())) {
                var segment = covered.get(next++);
                if (cursor.isBefore(segment.start())) gaps.add(new Interval(cursor,segment.start()));
                cursor = segment.end();
            }
            if (cursor.isBefore(shift.end())) gaps.add(new Interval(cursor,shift.end()));
        }
        return gaps;
    }

    private static Day summarize(Header h, List<Candidate> windows) {
        var covered = union(windows.stream().filter(w -> w.state()==State.ELIGIBLE)
            .map(w -> new Interval(w.start(),w.end())).toList());
        var gaps = gaps(h.expected(),covered);
        var states = EnumSet.noneOf(State.class);
        boolean overlap = false;
        Instant lastEnd = null;
        for (var w : windows) {
            states.add(w.state());
            // Even an unusable overlapping publication must be explicitly excluded.
            if (lastEnd!=null && w.start().isBefore(lastEnd)) overlap = true;
            if (lastEnd==null || w.end().isAfter(lastEnd)) lastEnd = w.end();
        }
        Status status;
        if (h.closedConflict()) status = Status.CLOSED_CONFLICT;
        else if (h.outside()) status = Status.OUTSIDE;
        else if (h.statisticsStart()==null) status = Status.UNKNOWN_START;
        else if (h.day().isBefore(h.statisticsStart())) status = Status.BEFORE_START;
        else if (h.revision()==null) status = Status.NO_CALENDAR;
        else if (h.expected().isEmpty()) status = Status.CLOSED;
        else if (h.source()==null) status = Status.NO_SOURCE;
        else if (states.contains(State.STALE)) status = Status.STALE;
        else if (h.asOf().isBefore(h.expected().getLast().end())) status = Status.ONGOING;
        else if (states.contains(State.UNRECONCILED)) status = Status.UNRECONCILED;
        else if (overlap) status = Status.OVERLAP;
        else if (!gaps.isEmpty()) status = Status.PARTIAL;
        else status = Status.COMPLETE;

        boolean retained = status==Status.OVERLAP && h.decision()!=null && h.count()==windows.size()
            && windows.stream().allMatch(w -> w.equivalent() && (!w.included() || w.state()==State.ELIGIBLE));
        if (retained) status = Status.COMPLETE;
        else if (status==Status.OVERLAP && h.decision()!=null) status = Status.REVIEW;

        var rows = new ArrayList<Window>();
        BigInteger paid = BigInteger.ZERO;
        BigInteger refund = BigInteger.ZERO;
        for (var w : windows) {
            boolean selected = status==Status.COMPLETE && w.state()==State.ELIGIBLE && (!retained || w.included());
            if (selected) {
                paid = paid.add(w.paid());
                refund = refund.add(w.refund());
            }
            rows.add(new Window(w.version(),w.start(),w.end(),w.state(),selected));
        }
        boolean complete = status==Status.COMPLETE;
        return new Day(h.store(),h.day(),h.statisticsStart(),h.region(),h.revision(),h.source(),h.sourceVersion(),
            h.expected(),covered,gaps,status,rows,overlap?h.decision():null,
            complete?paid:null,complete?refund:null,complete?paid.subtract(refund):null);
    }
}
