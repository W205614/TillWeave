package io.tillweave.reports;

import io.tillweave.identity.TenantAccess;
import io.tillweave.reports.Overview.Amounts;
import io.tillweave.reports.Overview.Period;
import io.tillweave.reports.Overview.Report;
import jakarta.servlet.http.HttpSession;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.annotation.SessionScope;
import org.springframework.web.server.ResponseStatusException;

@RestController
class Exports {
    private final TenantAccess access;
    private final Snapshots snapshots;
    private final PeriodFrames periods;

    Exports(TenantAccess access, Snapshots snapshots, PeriodFrames periods) {
        this.access = access;
        this.snapshots = snapshots;
        this.periods = periods;
    }

    @PostMapping("/api/companies/{company}/exports/{trace}")
    @Transactional
    ResponseEntity<byte[]> download(@PathVariable UUID company, @PathVariable UUID trace,
                                    Principal user, HttpSession session) {
        var member = access.current(session,user,company);
        member.require("HQ","REGION","MANAGER","ANALYST");
        if (!member.canExport()) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        var entry = snapshots.read(trace);
        if (entry == null || !entry.company().equals(company) || !entry.actor().equals(member.id())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        var allowed = access.stores(member).stream().map(TenantAccess.Store::id).collect(Collectors.toSet());
        if (!allowed.containsAll(entry.stores())) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        access.audit(member.id(),"OVERVIEW_EXPORTED",trace);
        return attachment(trace,entry.csv());
    }

    @PostMapping("/api/companies/{company}/periods/{trace}/export")
    @Transactional
    ResponseEntity<byte[]> period(@PathVariable UUID company, @PathVariable UUID trace,
                                  Principal user, HttpSession session) {
        var member = access.current(session,user,company);
        member.require("HQ","REGION","MANAGER","ANALYST");
        if (!member.canExport()) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        var frame = periods.read(trace,company,member,access.stores(member));
        if (!snapshots.accepts(frame.report().stores().size())) throw new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE);
        access.audit(member.id(),"PERIOD_EXPORTED",trace);
        return attachment(trace,PeriodCsv.write(frame));
    }

    private ResponseEntity<byte[]> attachment(UUID trace, byte[] contents) {
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
            .header(HttpHeaders.CONTENT_DISPOSITION,"attachment; filename=\"tillweave-"+trace+".csv\"")
            .cacheControl(CacheControl.noStore()).body(contents);
    }

    @Component
    @SessionScope
    static class Snapshots {
        record Entry(UUID company, UUID actor, List<UUID> stores, byte[] csv) {}
        private final LinkedHashMap<UUID,Entry> recent = new LinkedHashMap<>();
        private final int maxStores;

        Snapshots(@Value("${tw.export.max-stores:500}") int maxStores) {
            this.maxStores = maxStores;
        }

        synchronized Entry read(UUID trace) {
            return recent.get(trace);
        }

        boolean accepts(int count) {
            return count>0 && count<=maxStores;
        }

        void save(UUID company, UUID actor, Report report) {
            var ids = report.rows().stream().map(r -> r.store().id()).toList();
            var entry = new Entry(company,actor,ids,csv(report));
            synchronized (this) {
                recent.put(report.trace(),entry);
                if (recent.size()>5) recent.pollFirstEntry();
            }
        }
    }

    static String text(String value) {
        String clean = value.stripLeading();
        boolean prefix = !clean.isEmpty() && "=+-@＝＋－＠".indexOf(clean.charAt(0))>=0;
        return "\"" + (prefix ? "\t" : "") + value.replace("\"","\"\"") + "\"";
    }

    private static String amounts(Amounts a) {
        return a == null ? ",,,," : String.join(",",a.paid(),a.refund(),a.net(),
            Long.toString(a.orders()),Objects.toString(a.ticket(),""));
    }

    private static String period(Period p) {
        if (p == null) return amounts(null)+",未发布,";
        String status = p.exclusions().isEmpty() ? "完整" : String.join(" / ",p.exclusions());
        status += " "+p.coverage();
        return amounts(p.amounts())+","+text(status)+","+p.version();
    }

    static byte[] csv(Report report) {
        StringBuilder output = new StringBuilder("\uFEFF门店编码,门店名称,本期日期,上周日期,开始,结束,时区,来源,可比,")
            .append("本期支付元,本期退款元,本期净销售元,本期订单数,本期客单价元,本期状态,本期版本,")
            .append("上周支付元,上周退款元,上周净销售元,上周订单数,上周客单价元,上周状态,上周版本,")
            .append("净销售差额元,口径,查询编号\r\n");
        var time = DateTimeFormatter.ISO_LOCAL_TIME;
        String end = report.end().equals(LocalTime.MIDNIGHT) ? "次日 00:00:00" : time.format(report.end());
        String window = report.day()+","+report.baselineDay()+","+time.format(report.start())+","+end+","
            +report.zone()+","+text(report.source())+",";
        String unfinished = switch (report.phase()) {
            case scheduled -> "未开始";
            case ongoing -> "进行中";
            case ended -> null;
        };
        String suffix = ","+report.definition()+","+report.trace()+"\r\n";
        for (var row : report.rows()) {
            output.append(text(row.store().code())).append(',').append(text(row.store().name())).append(',')
                .append(window).append(row.difference()==null ? "否," : "是,")
                .append(unfinished==null ? period(row.current()) : amounts(null)+","+unfinished+",").append(',').append(period(row.baseline())).append(',')
                .append(Objects.toString(row.difference(),"")).append(suffix);
        }
        output.append(",可比合计,").append(window).append(report.comparable()).append('/')
            .append(report.rows().size()).append(',').append(amounts(report.current())).append(",,,")
            .append(amounts(report.baseline())).append(",,,").append(Objects.toString(report.difference(),""))
            .append(suffix);
        return output.toString().getBytes(StandardCharsets.UTF_8);
    }
}
