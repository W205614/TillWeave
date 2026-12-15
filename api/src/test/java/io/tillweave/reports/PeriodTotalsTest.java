package io.tillweave.reports;

import io.tillweave.identity.TenantAccess.Store;
import io.tillweave.reports.DailyCoverage.Day;
import io.tillweave.reports.DailyCoverage.Status;
import io.tillweave.reports.PeriodReports.Period;
import io.tillweave.reports.PeriodReports.Range;
import io.tillweave.reports.PeriodTotals.RatedDay;
import java.math.BigInteger;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PeriodTotalsTest {
    private final Store shop = new Store(UUID.randomUUID(),"P1","跨月店");
    private final LocalDate monday = LocalDate.of(2026,11,30);

    private RatedDay day(int offset, Status status, Long net, Long target) {
        var amount = net==null ? null : BigInteger.valueOf(net);
        var data = new Day(shop,monday.plusDays(offset),monday,null,1,"cashier",1,List.of(),List.of(),List.of(),
            status,List.of(),null,amount,BigInteger.ZERO,amount);
        return new RatedDay(data,target==null?null:BigInteger.valueOf(target),target==null?null:1);
    }

    @Test
    void currentWeekEndsYesterdayEvenWhenTodayHasPublishedSales() {
        var tuesday = monday.plusDays(1);
        var week = Range.of(Period.WEEK,tuesday,tuesday);
        assertEquals(monday,week.start());
        assertEquals(monday.plusDays(6),week.end());
        assertEquals(monday,week.cutoff());
        var rows = List.of(day(0,Status.COMPLETE,90000L,80000L),day(1,Status.COMPLETE,60000L,80000L),
            day(2,Status.CLOSED,null,null),day(3,Status.CLOSED,null,null),day(4,Status.CLOSED,null,null),
            day(5,Status.CLOSED,null,null),day(6,Status.CLOSED,null,null));
        var summary = PeriodTotals.summarize(rows,week.cutoff(),tuesday);
        assertEquals("1600.00",summary.plan().target());
        assertEquals("800.00",summary.progress().target());
        assertEquals("900.00",summary.progress().actual());
        assertEquals("112.50",summary.progress().rate());
        assertNull(Range.of(Period.WEEK,monday,monday).cutoff());
        assertNull(Range.of(Period.MONTH,tuesday,tuesday).cutoff());
        assertEquals(tuesday,Range.of(Period.DAY,tuesday,tuesday).cutoff());
    }

    @Test
    void unresolvedDaysBlockTotalsAndFutureGapsDoNotBlockProgress() {
        var baseline = day(0,Status.COMPLETE,-1L,32L);
        var gaps = List.of(baseline,day(1,Status.BEFORE_START,null,null),day(2,Status.ONGOING,null,null));
        var summary = PeriodTotals.summarize(gaps,monday,monday.plusDays(1));
        assertEquals("-3.13",summary.progress().rate());
        assertEquals(1,summary.futureGaps().get("NO_TARGET"));
        assertNull(summary.plan().target());
        assertEquals("0.32",summary.plan().knownTarget());
        for (var status : List.of(Status.NO_CALENDAR,Status.UNKNOWN_START,Status.CLOSED_CONFLICT)) {
            var row = day(1,status,null,null);
            var combined = PeriodTotals.summarize(List.of(baseline,row),monday.plusDays(1),monday.plusDays(2));
            assertEquals(1,combined.progress().unresolved());
            assertNull(combined.progress().actual());
            assertNull(combined.progress().rate());
        }
        var closed = day(0,Status.CLOSED,null,null);
        var idle = PeriodTotals.summarize(List.of(closed),monday,monday);
        assertNull(idle.progress().actual());
        assertNull(idle.progress().rate());
        var afterChange = PeriodTotals.summarize(List.of(day(0,Status.CLOSED,null,500L)),monday,monday);
        assertEquals(1,afterChange.progress().gaps().get("TARGET_CONFLICT"));
        assertEquals("5.00",afterChange.plan().knownTarget());
        assertNull(afterChange.progress().target());
    }
}
