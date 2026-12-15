package io.tillweave.reports;

import io.tillweave.identity.TenantAccess;
import io.tillweave.identity.TenantAccess.Store;
import io.tillweave.reports.DailyCoverage.*;
import jakarta.servlet.http.HttpSession;
import java.security.Principal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
class DailyReports {
    private final TenantAccess access;
    private final DailyCoverage coverage;

    DailyReports(TenantAccess access, DailyCoverage coverage) {
        this.access = access;
        this.coverage = coverage;
    }

    record Details(Store store, LocalDate day, LocalDate statisticsStart, Region region, Integer calendarRevision,
                   String source, Integer sourceVersion, List<Interval> expected, List<Interval> covered,
                   List<Interval> gaps, Status status, List<Window> windows, Integer selectionVersion,
                   String paid, String refund, String net) {
        static Details of(Day result) {
            boolean complete = result.status()==Status.COMPLETE;
            return new Details(result.store(),result.day(),result.statisticsStart(),result.region(),result.calendarRevision(),
                result.source(),result.sourceVersion(),result.expected(),result.covered(),result.gaps(),result.status(),
                result.windows(),result.selectionVersion(),complete?Overview.yuan(result.paidFen()):null,
                complete?Overview.yuan(result.refundFen()):null,complete?Overview.yuan(result.netFen()):null);
        }
    }

    @GetMapping("/api/companies/{company}/overview/daily")
    @Transactional(isolation=Isolation.REPEATABLE_READ)
    Details day(@PathVariable UUID company, Principal user, HttpSession session, @RequestParam UUID store,
                @RequestParam LocalDate day) {
        var actor = access.current(session,user,company);
        actor.require("HQ","REGION","ANALYST","MANAGER");
        if (day.getYear()<2 || day.getYear()>9999) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        Store authorized = access.stores(actor).stream().filter(s -> s.id().equals(store)).findFirst()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        var result = coverage.read(List.of(authorized),day,day).getFirst();
        return Details.of(result);
    }

    @ExceptionHandler(PessimisticLockingFailureException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    void concurrentChange() {}
}
