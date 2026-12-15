package io.tillweave.reports;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.context.annotation.SessionScope;
import org.springframework.web.server.ResponseStatusException;

@Component
@SessionScope
class InquiryFrames {
    record Period(UUID version, java.time.Instant published, List<String> exclusions, int received, int expected, String coverage, Overview.Amounts amounts) {
        static Period of(Overview.Period p) {
            return p==null ? null : new Period(p.version(),p.published(),p.exclusions(),p.received(),p.expected(),p.coverage(),p.amounts());
        }
        boolean comparable() { return exclusions.isEmpty(); }
    }
    record Action(UUID id, int revision, String status, int version) {
        static Action of(Overview.Alert a) {
            return a==null ? null : new Action(a.id(),a.revision(),a.status(),a.version());
        }
    }
    record Location(UUID store, String code, Period current, Period baseline, Action action) {
        boolean comparable() {
            return current!=null && baseline!=null && current.comparable() && baseline.comparable();
        }
    }
    record Selection(String sku, Integer from, Integer until) {}
    record Scope(LocalDate day, LocalTime start, LocalTime end, String source, int definition,
                 List<Location> locations, Selection selection) {
        boolean ready() { return locations.stream().allMatch(Location::comparable); }
    }
    private record Frame(UUID company, UUID actor, Scope scope) {}
    private final LinkedHashMap<UUID,Frame> frames = new LinkedHashMap<>();

    synchronized void capture(UUID company, UUID actor, Overview.Report report) {
        var rows = report.rows().stream().map(r -> new Location(r.store().id(),r.store().code(),
            Period.of(r.current()),Period.of(r.baseline()),Action.of(r.alert()))).toList();
        var scope = new Scope(report.day(),report.start(),report.end(),report.source(),report.definition(),rows,null);
        frames.put(report.trace(),new Frame(company,actor,scope));
        if (frames.size()>5) frames.pollFirstEntry();
    }

    synchronized Scope select(UUID company, UUID actor, UUID trace, UUID store, Selection selection) {
        var frame = frames.get(trace);
        if (frame==null || !company.equals(frame.company()) || !actor.equals(frame.actor())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        var s = frame.scope();
        var rows = s.locations().stream().filter(l -> store==null || store.equals(l.store())).toList();
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return new Scope(s.day(),s.start(),s.end(),s.source(),s.definition(),rows,selection);
    }
}
