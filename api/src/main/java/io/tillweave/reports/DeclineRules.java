package io.tillweave.reports;

import io.tillweave.identity.TenantAccess;
import jakarta.servlet.http.HttpSession;
import java.security.Principal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/companies/{company}/decline-rules")
class DeclineRules {
    private final TenantAccess access;
    private final JdbcClient db;

    DeclineRules(TenantAccess access, JdbcClient db) {
        this.access = access;
        this.db = db;
    }

    record Rule(UUID id, LocalDate effectiveOn, int dropBps, int minOrders) {}
    record Schedule(LocalDate today, LocalDate earliest, List<Rule> rules) {}

    private UUID authorize(UUID company, HttpSession session, Principal user) {
        var actor = access.current(session,user,company);
        actor.require("DATA");
        if (!actor.canConfigureRules()) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return actor.id();
    }

    private Schedule schedule() {
        var rules = db.sql("""
            select rule_id as id,effective_on,drop_bps,min_orders from tw.decline_rule
            order by effective_on desc
            """).query(Rule.class).list();
        return db.sql("""
            select today, greatest(today,?::date,
                (select (max(starts_at) at time zone 'Asia/Shanghai')::date from tw.metric_version))+1
            from (select (clock_timestamp() at time zone 'Asia/Shanghai')::date today) t
            """).param(rules.getFirst().effectiveOn())
            .query((row,i) -> new Schedule(row.getObject(1,LocalDate.class),
                row.getObject(2,LocalDate.class),rules)).single();
    }

    @GetMapping
    @Transactional
    Schedule get(@PathVariable UUID company, HttpSession session, Principal user) {
        authorize(company,session,user);
        return schedule();
    }

    @PostMapping
    @Transactional
    @ResponseStatus(HttpStatus.CREATED)
    Schedule append(@PathVariable UUID company, HttpSession session, Principal user,
                    @RequestParam UUID previous,
                    @RequestParam @DateTimeFormat(iso=DateTimeFormat.ISO.DATE) LocalDate effectiveOn,
                    @RequestParam int dropBps, @RequestParam int minOrders) {
        var actor = authorize(company,session,user);
        if (dropBps<1 || dropBps>10000 || minOrders<1 || effectiveOn.getYear()>9999 || effectiveOn.getYear()<1) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        // Publication takes the shared side before choosing a rule for either period.
        db.sql("select pg_advisory_xact_lock(hashtextextended(tw.current_tenant()::text,3))")
            .query((row,i) -> true).single();
        var current = schedule();
        if (!current.rules().getFirst().id().equals(previous) || effectiveOn.isBefore(current.earliest())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
        UUID id = db.sql("""
            insert into tw.decline_rule(tenant_id,effective_on,drop_bps,min_orders)
            values(tw.current_tenant(),?,?,?) returning rule_id
            """).params(effectiveOn,dropBps,minOrders).query(UUID.class).single();
        access.audit(actor,"DECLINE_RULE_SCHEDULED",id);
        return schedule();
    }
}
