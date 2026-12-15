package io.tillweave.reports;

import io.tillweave.reports.DailyCoverage.Day;
import io.tillweave.reports.DailyCoverage.Status;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.*;

import static io.tillweave.reports.Overview.yuan;

final class PeriodTotals {
    record RatedDay(Day data, BigInteger targetFen, Integer targetRevision) {
        boolean conflict() {
            return targetFen!=null && (data.status()==Status.CLOSED || data.status()==Status.CLOSED_CONFLICT);
        }
    }
    record Totals(int expected, Integer complete, int targeted, int unresolved,
                  String actual, String target, String knownTarget, String difference, String rate,
                  Map<String,Integer> gaps) {}
    record Summary(Totals progress, Totals plan, Map<String,Integer> futureGaps) {}

    static Summary summarize(List<RatedDay> days, LocalDate cutoff, LocalDate today) {
        var plan = new Bucket();
        var progress = new Bucket();
        var future = new Bucket();
        for (var day : days) {
            plan.add(day,false);
            if (cutoff!=null && !day.data().day().isAfter(cutoff)) progress.add(day,true);
            if (day.data().day().isAfter(today)) future.add(day,false);
        }
        return new Summary(cutoff==null ? null : progress.result(true),plan.result(false),future.gaps);
    }

    private static class Bucket {
        int expected, complete, targeted, unresolved;
        BigInteger actual = BigInteger.ZERO, known = BigInteger.ZERO;
        final Map<String,Integer> gaps = new TreeMap<>();

        void add(RatedDay day, boolean sales) {
            var status = day.data().status();
            if (status==Status.BEFORE_START || status==Status.CLOSED && !day.conflict()) return;
            if (day.targetFen()!=null) {
                known = known.add(day.targetFen());
                targeted++;
            }
            // An unknown day or a conflict cannot quietly shrink the denominator.
            if (status==Status.UNKNOWN_START || status==Status.NO_CALENDAR ||
                status==Status.CLOSED_CONFLICT || day.conflict()) {
                unresolved++;
                gaps.merge(status.name(),1,Integer::sum);
                if (day.conflict()) gaps.merge("TARGET_CONFLICT",1,Integer::sum);
                return;
            }
            expected++;
            if (day.targetFen()==null) gaps.merge("NO_TARGET",1,Integer::sum);
            if (!sales) return;
            if (status==Status.COMPLETE) {
                actual = actual.add(day.data().netFen());
                complete++;
            } else {
                gaps.merge(status.name(),1,Integer::sum);
            }
        }

        Totals result(boolean sales) {
            boolean eligible = expected>0 && unresolved==0;
            boolean hasActual = eligible && sales && complete==expected;
            boolean hasTarget = eligible && targeted==expected;
            boolean comparable = hasActual && hasTarget;
            return new Totals(expected,sales?complete:null,targeted,unresolved,
                hasActual ? yuan(actual) : null,hasTarget ? yuan(known) : null,
                !hasTarget && targeted>0 ? yuan(known) : null,comparable ? yuan(actual.subtract(known)) : null,
                comparable ? new BigDecimal(actual).movePointRight(2)
                    .divide(new BigDecimal(known),2,RoundingMode.HALF_UP).toPlainString() : null,gaps);
        }
    }
}
