package io.tillweave.identity;

import jakarta.servlet.http.HttpSession;
import java.security.Principal;
import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
class Membership {
    private final TenantAccess access;
    private final JdbcClient db;

    Membership(TenantAccess access, JdbcClient db) {
        this.access = access;
        this.db = db;
    }

    record Company(UUID id, String name) {}
    record Context(UUID company, String role, List<TenantAccess.Store> stores, boolean canRecompute, boolean canImport, boolean canConfigureRules,
                   boolean canPublishTargets, boolean canSelectWindows, boolean canHandle) {}

    private Context scope(UUID company, TenantAccess.Member actor) {
        return new Context(company,actor.role(),access.stores(actor),actor.canRecompute(),actor.canImport(),
            actor.canConfigureRules(),actor.canPublishTargets(),actor.canSelectWindows(),actor.handlesAlerts());
    }

    @GetMapping("/companies")
    List<Company> companies(Principal user) {
        return db.sql("select * from tw.companies(?)").param(user.getName())
            .query((rs,i) -> new Company(rs.getObject(1,UUID.class), rs.getString(2))).list();
    }

    @PostMapping("/session/companies/{company}")
    @Transactional
    Context select(@PathVariable UUID company, Principal user, HttpSession session) {
        var member = access.resolve(user, company);
        var context = scope(company,member);
        session.setAttribute("company", company);
        return context;
    }

    @GetMapping("/companies/{company}/scope")
    @Transactional
    Context context(@PathVariable UUID company, Principal user, HttpSession session) {
        var actor = access.current(session, user, company);
        return scope(company,actor);
    }
}
