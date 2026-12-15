package io.tillweave.reports;

import io.tillweave.reports.DailyCoverage.Region;
import io.tillweave.reports.PeriodReports.Range;
import io.tillweave.reports.PeriodTotals.RatedDay;
import io.tillweave.reports.PeriodTotals.Summary;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
class RegionRankings {
    private final JdbcClient db;

    RegionRankings(JdbcClient db) { this.db = db; }

    record Row(Region region, List<UUID> stores, Summary summary, boolean limited, Integer rank) {}

    private static int compare(Row a, Row b) {
        var x = a.summary().progress();
        var y = b.summary().progress();
        // Compare exact amounts before rounding the percentage for display.
        return new BigDecimal(y.actual()).multiply(new BigDecimal(x.target()))
            .compareTo(new BigDecimal(x.actual()).multiply(new BigDecimal(y.target())));
    }

    List<Row> read(List<RatedDay> days, Range range, LocalDate today) {
        var groups = new HashMap<Region,List<RatedDay>>();
        var included = new HashSet<UUID>();
        for (var day : days) {
            included.add(day.data().store().id());
            if (day.data().status()==DailyCoverage.Status.BEFORE_START) continue;
            groups.computeIfAbsent(day.data().region(), key -> new ArrayList<>()).add(day);
        }
        if (groups.isEmpty()) return List.of();
        // Check completeness without including any excluded store's identity, counts or amounts in the report.
        var excluded = db.sql("""
            select coalesce(c.region_id,s.region_id) as region, min(:start::date+n) as missing_since
            from tw.store s join tw.region r using(tenant_id,region_id)
            cross join generate_series(0,:through::date-:start::date) n
            left join tw.calendar_day c on c.tenant_id=s.tenant_id and c.store_id=s.store_id
                and c.business_date=:start::date+n
            where s.active and r.active and (s.statistics_start is null or s.statistics_start<=:start::date+n)
              and (s.store_id not in (:ids) or c.region_id is null)
            group by coalesce(c.region_id,s.region_id)
            """).param("through",range.end()).param("start",range.start()).param("ids",included)
            .query(rs -> {
                var dates = new HashMap<UUID,LocalDate>();
                while (rs.next()) dates.put(rs.getObject(1,UUID.class),rs.getObject(2,LocalDate.class));
                return dates;
            });
        var ranked = new ArrayList<Row>();
        var others = new ArrayList<Row>();
        groups.forEach((region,items) -> {
            var summary = PeriodTotals.summarize(items,range.cutoff(),today);
            var stores = items.stream().map(day -> day.data().store().id()).distinct().toList();
            var missing = region==null ? null : excluded.get(region.id());
            boolean limited = region==null || missing!=null;
            var row = new Row(region,stores,summary,limited,null);
            if (region!=null && summary.progress()!=null && summary.progress().rate()!=null &&
                (missing==null || missing.isAfter(range.cutoff()))) ranked.add(row);
            else others.add(row);
        });
        var codes = Comparator.comparing(Row::region, Comparator.nullsLast(Comparator.comparing(Region::code)));
        Comparator<Row> rates = RegionRankings::compare;
        ranked.sort(rates.thenComparing(codes));
        others.sort(codes);
        int rank = 0;
        for (int i=0; i<ranked.size(); i++) {
            var row = ranked.get(i);
            if (i==0 || compare(ranked.get(i-1),row)!=0) rank = i+1;
            ranked.set(i,new Row(row.region(),row.stores(),row.summary(),row.limited(),rank));
        }
        ranked.addAll(others);
        return List.copyOf(ranked);
    }
}
