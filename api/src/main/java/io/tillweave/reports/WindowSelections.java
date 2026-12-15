package io.tillweave.reports;

import io.tillweave.identity.TenantAccess;
import io.tillweave.identity.TenantAccess.Store;
import io.tillweave.reports.DailyCoverage.*;
import jakarta.servlet.http.HttpSession;
import java.security.Principal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/companies/{company}/stores/{store}/window-selections")
class WindowSelections {
    private final JdbcClient db;
    private final TenantAccess access;
    private final DailyCoverage coverage;

    WindowSelections(JdbcClient db, TenantAccess access, DailyCoverage coverage) {
        this.db = db;
        this.access = access;
        this.coverage = coverage;
    }

    record Input(LocalDate day, String source, Integer sourceVersion, Integer calendarRevision,
                 Integer selectionVersion, List<UUID> candidates, List<UUID> selected) {
        Input {
            if (day==null || day.getYear()<2 || day.getYear()>9999 || source==null ||
                    !source.matches("[A-Za-z0-9_-]{1,80}") || sourceVersion==null || sourceVersion<1 ||
                    calendarRevision==null || calendarRevision<1 || selectionVersion!=null && selectionVersion<1 ||
                    candidates==null || candidates.isEmpty() || candidates.stream().anyMatch(Objects::isNull) ||
                    selected==null || selected.stream().anyMatch(Objects::isNull) ||
                    new HashSet<>(candidates).size()!=candidates.size() || new HashSet<>(selected).size()!=selected.size()) {
                throw new IllegalArgumentException("Invalid selection");
            }
            candidates = candidates.stream().sorted().toList();
            selected = selected.stream().sorted().toList();
        }
    }
    record Decision(UUID requestId, Input input, String reason) {
        Decision {
            if (requestId==null || input==null || reason==null || reason.isBlank() || reason.length()>500) {
                throw new IllegalArgumentException("Invalid decision");
            }
            reason = reason.strip();
        }
    }
    record Review(LocalDate day, String source, Integer sourceVersion, Integer calendarRevision,
                  Integer selectionVersion, Status status, List<Window> windows, List<Interval> expected,
                  List<Interval> collisions) {}
    record Preview(List<Interval> gaps, List<Interval> conflicts, boolean complete) {}

    private static class InvalidChoice extends RuntimeException {
        InvalidChoice(String issue) { super(issue); }
    }

    @ExceptionHandler(InvalidChoice.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    Map<String,String> invalidChoice(InvalidChoice issue) {
        return Map.of("issue",issue.getMessage());
    }

    private TenantAccess.Member authorize(UUID company, Principal user, HttpSession session) {
        var actor = access.current(session,user,company);
        actor.require("DATA");
        if (!actor.canSelectWindows()) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return actor;
    }

    private Store store(TenantAccess.Member actor, UUID id) {
        return access.stores(actor).stream().filter(s -> s.id().equals(id)).findFirst()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    @GetMapping
    @Transactional(isolation=Isolation.REPEATABLE_READ)
    Review get(@PathVariable UUID company, @PathVariable UUID store, Principal user,
               HttpSession session, @RequestParam LocalDate day) {
        var shop = store(authorize(company,user,session),store);
        if (day.getYear()<2 || day.getYear()>9999) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var report = coverage.read(List.of(shop),day,day).getFirst();
        return new Review(day,report.source(),report.sourceVersion(),report.calendarRevision(),
            report.selectionVersion(),report.status(),report.windows(),report.expected(),collisions(report.windows()));
    }

    @PostMapping("/preview")
    @Transactional(isolation=Isolation.REPEATABLE_READ)
    Preview preview(@PathVariable UUID company, @PathVariable UUID store, Principal user, HttpSession session,
                    @RequestBody Input input) {
        return check(store(authorize(company,user,session),store),input);
    }

    private Preview check(Store shop, Input input) {
        var report = coverage.read(List.of(shop),input.day(),input.day()).getFirst();
        if (report.status()!=Status.OVERLAP && report.status()!=Status.REVIEW ||
                !input.source().equals(report.source()) || !input.sourceVersion().equals(report.sourceVersion()) ||
                !input.calendarRevision().equals(report.calendarRevision()) ||
                !Objects.equals(input.selectionVersion(),report.selectionVersion()) ||
                !input.candidates().equals(report.windows().stream().map(Window::version).sorted().toList())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
        var keep = Set.copyOf(input.selected());
        var chosen = report.windows().stream().filter(w -> keep.contains(w.version()) && w.state()==State.ELIGIBLE).toList();
        if (chosen.size()!=keep.size()) throw new InvalidChoice("INELIGIBLE_WINDOW");
        var conflicts = collisions(chosen);
        var covered = DailyCoverage.union(chosen.stream().map(w -> new Interval(w.start(),w.end())).toList());
        var gaps = DailyCoverage.gaps(report.expected(),covered);
        return new Preview(gaps,conflicts,gaps.isEmpty() && conflicts.isEmpty());
    }

    // Windows arrive in start/end order. Contained ranges may overlap more than one other publication.
    private static List<Interval> collisions(List<Window> windows) {
        var overlaps = new ArrayList<Interval>();
        Instant last = null;
        for (var w : windows) {
            if (last!=null && w.start().isBefore(last)) {
                overlaps.add(new Interval(w.start(),w.end().isBefore(last)?w.end():last));
            }
            if (last==null || w.end().isAfter(last)) last = w.end();
        }
        return DailyCoverage.union(overlaps);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    TenantAccess.Receipt save(@PathVariable UUID company, @PathVariable UUID store, Principal user,
                              HttpSession session, @RequestBody Decision request) {
        var actor = authorize(company,user,session);
        store(actor,store);
        // Serialize with publication and store changes. Recheck grants after taking the store lock.
        db.sql("""
            select s.store_id from tw.store s join tw.region r using(tenant_id,region_id)
            where s.store_id=? and s.active and r.active for update of s for share of r
            """).param(store).query(UUID.class).optional()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        var shop = store(actor,store);
        var input = request.input();
        return access.change(actor.id(),"WINDOW_SELECTION",request.requestId(),store+":"+input+":"+request.reason(),() -> {
            db.sql("select tw.lock_generation(?)").param(store).query(Long.class).single();
            var preview = check(shop,input);
            if (!preview.conflicts().isEmpty()) throw new InvalidChoice("OVERLAP");
            if (!preview.gaps().isEmpty()) throw new InvalidChoice("GAP");
            int revision = input.selectionVersion()==null ? 1 : input.selectionVersion()+1;
            db.sql("""
                insert into tw.window_selection(tenant_id,store_id,business_date,revision,source,source_version,
                    calendar_revision,definition,actor_id,request_id,reason)
                values (tw.current_tenant(),?,?,?,?,?,?,?,?,?,?)
                """).params(store,input.day(),revision,input.source(),input.sourceVersion(),
                    input.calendarRevision(),Overview.DEFINITION,actor.id(),request.requestId(),request.reason()).update();
            db.sql("""
                insert into tw.window_choice(tenant_id,store_id,business_date,revision,version_id,selected)
                select tw.current_tenant(),:store,:day,:revision,v,v=any(array[:selected]::uuid[])
                from unnest(array[:all]::uuid[]) v
                """).param("store",store).param("day",input.day()).param("revision",revision)
                .param("selected",input.selected()).param("all",input.candidates()).update();
            return new TenantAccess.Receipt(store,revision);
        });
    }

    @ExceptionHandler(PessimisticLockingFailureException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    void concurrentChange() {}
}
