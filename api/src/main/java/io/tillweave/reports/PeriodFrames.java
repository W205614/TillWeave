package io.tillweave.reports;

import io.tillweave.identity.TenantAccess.Member;
import io.tillweave.identity.TenantAccess.Store;
import io.tillweave.reports.PeriodReports.Report;
import io.tillweave.reports.PeriodTotals.RatedDay;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.context.annotation.SessionScope;
import org.springframework.web.server.ResponseStatusException;

@Component
@SessionScope
class PeriodFrames {
    record Frame(UUID company, UUID actor, String role, Report report, List<RatedDay> days) {
        List<RatedDay> days(UUID store) {
            var rows = days.stream().filter(d -> d.data().store().id().equals(store)).toList();
            if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
            return rows;
        }
    }
    private final LinkedHashMap<UUID,Frame> recent = new LinkedHashMap<>();

    synchronized void save(UUID company, Member actor, Report report, List<RatedDay> days) {
        recent.put(report.trace(),new Frame(company,actor.id(),actor.role(),report,List.copyOf(days)));
        if (recent.size()>5) recent.pollFirstEntry();
    }

    synchronized Frame read(UUID trace, UUID company, Member actor, List<Store> current) {
        var frame = recent.get(trace);
        if (frame==null || !company.equals(frame.company()) || !actor.id().equals(frame.actor()) ||
            !actor.role().equals(frame.role())) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        var allowed = current.stream().map(Store::id).collect(Collectors.toSet());
        if (frame.report().stores().stream().anyMatch(row -> !allowed.contains(row.store().id()))) {
            recent.remove(trace);
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return frame;
    }
}
