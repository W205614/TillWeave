package io.tillweave.reports;

import io.tillweave.identity.TenantAccess.Store;
import io.tillweave.reports.DailyCoverage.Region;
import io.tillweave.reports.PeriodTotals.RatedDay;
import io.tillweave.reports.PeriodTotals.Summary;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

import static io.tillweave.reports.Exports.text;

final class PeriodCsv {
    private static final int PROGRESS_COLUMNS = 10, PLAN_COLUMNS = 6, DAY_COLUMNS = 11;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss").withZone(Overview.ZONE);
    private final StringBuilder out = new StringBuilder("\uFEFF查询编号,周期,开始日期,结束日期,实际截止日,查询时间（北京时间）,时区,口径,行类型,区域编码,区域名称,排名,门店编码,门店名称,")
        .append("应覆盖门店日,实际完整门店日,已有目标门店日,待核门店日,净销售元,同期目标元,已知目标小计元,差额元,达成率%,累计缺口,")
        .append("全期应覆盖门店日,全期已设目标门店日,全期目标元,全期已知目标小计元,全期缺口,未来缺口,")
        .append("营业日,日历修订,来源,来源版本,窗口选择版本,目标版本,日目标元,日净销售元,日状态,未覆盖时间（北京时间）,时段及指标版本（北京时间）\r\n");
    private final String prefix;

    private PeriodCsv(PeriodReports.Report report) {
        prefix = report.trace()+","+report.period()+","+report.start()+","+report.end()+","
            +value(report.cutoff())+","+TIME.format(report.generated())+","+report.zone()+","+report.definition()+",";
    }

    static byte[] write(PeriodFrames.Frame frame) {
        var csv = new PeriodCsv(frame.report());
        csv.summary("合计",null,null,null,frame.report().total());
        for (var row : frame.report().regions()) {
            var type = row.region()==null ? "区域待核" : row.limited() ? "区域（仅授权范围）" : "区域";
            csv.summary(type,row.region(),row.rank(),null,row.summary());
        }
        for (var row : frame.report().stores()) csv.summary("门店",null,null,row.store(),row.summary());
        for (var day : frame.days()) csv.day(day,day.data().day().isAfter(frame.report().today()));
        return csv.out.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static String value(Object item) { return Objects.toString(item,""); }

    private static String gaps(Map<String,Integer> values) {
        return values.entrySet().stream().map(e -> e.getKey()+" "+e.getValue()).collect(Collectors.joining(" / "));
    }

    private void begin(String type, Region region, Integer rank, Store store) {
        out.append(prefix).append(type).append(',')
            .append(region==null ? "," : text(region.code())+","+text(region.name())).append(',')
            .append(value(rank)).append(',')
            .append(store==null ? "," : text(store.code())+","+text(store.name())).append(',');
    }

    private void summary(String type, Region region, Integer rank, Store store, Summary totals) {
        begin(type,region,rank,store);
        var p = totals.progress();
        var plan = totals.plan();
        if (p==null) out.append(",".repeat(PROGRESS_COLUMNS));
        else out.append(p.expected()).append(',').append(p.complete()).append(',').append(p.targeted()).append(',')
            .append(p.unresolved()).append(',').append(value(p.actual())).append(',').append(value(p.target())).append(',')
            .append(value(p.knownTarget())).append(',').append(value(p.difference())).append(',').append(value(p.rate()))
            .append(',').append(text(gaps(p.gaps()))).append(',');
        out.append(plan.expected()).append(',').append(plan.targeted()).append(',').append(value(plan.target())).append(',')
            .append(value(plan.knownTarget())).append(',').append(text(gaps(plan.gaps()))).append(',')
            .append(text(gaps(totals.futureGaps()))).append(",".repeat(DAY_COLUMNS)).append("\r\n");
    }

    private void day(RatedDay row, boolean future) {
        var d = row.data();
        begin("门店日",d.region(),null,d.store());
        String gaps = future ? "" : d.gaps().stream().map(i -> interval(i.start(),i.end())).collect(Collectors.joining(" / "));
        String windows = future ? "" : d.windows().stream().map(w -> interval(w.start(),w.end())+" "+w.state()+" "
            +(w.selected()?"纳入":"未纳入")+" "+w.version()).collect(Collectors.joining(" / "));
        out.append(",".repeat(PROGRESS_COLUMNS+PLAN_COLUMNS)).append(d.day()).append(',').append(value(d.calendarRevision())).append(',')
            .append(d.source()==null ? "" : text(d.source())).append(',').append(value(d.sourceVersion())).append(',')
            .append(future ? "" : value(d.selectionVersion())).append(',').append(value(row.targetRevision())).append(',')
            .append(row.targetFen()==null ? "" : Overview.yuan(row.targetFen())).append(',')
            .append(future || d.netFen()==null ? "" : Overview.yuan(d.netFen())).append(',')
            .append(future && d.status()==DailyCoverage.Status.ONGOING ? "计划营业" : d.status().name())
            .append(row.conflict() ? " TARGET_CONFLICT" : "").append(',').append(text(gaps)).append(',')
            .append(text(windows)).append("\r\n");
    }

    private static String interval(Instant start, Instant end) {
        return TIME.format(start)+"–"+TIME.format(end);
    }
}
