package io.tillweave.reports;

import io.tillweave.identity.TenantAccess;
import jakarta.servlet.http.HttpSession;
import java.security.Principal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/companies/{company}/recomputations")
class Recomputations {
    private final TenantAccess access;
    private final JdbcClient db;

    Recomputations(TenantAccess access, JdbcClient db) {
        this.access = access;
        this.db = db;
    }

    record Publication(UUID version, String store, String source, Instant start, Instant end,
                       boolean stale, UUID job, String state) {}

    private TenantAccess.Member authorize(UUID company, Principal user, HttpSession session) {
        var actor = access.current(session,user,company);
        if (!actor.canRecompute()) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return actor;
    }

    @GetMapping
    @Transactional
    List<Publication> windows(@PathVariable UUID company, HttpSession session, Principal user,
                              @RequestParam(required=false) UUID store, @RequestParam(defaultValue="0") int page) {
        var actor = authorize(company,user,session);
        if (page<0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var ids = access.stores(actor).stream().map(TenantAccess.Store::id)
            .filter(id -> store==null || store.equals(id)).toList();
        if (ids.isEmpty() && store!=null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        if (ids.isEmpty()) return List.of();
        return db.sql("""
            select m.version_id,s.name,m.source,m.starts_at,m.ends_at,m.stale,j.job_id,j.state
            from tw.latest_metric m join tw.store s using(tenant_id,store_id)
            left join lateral (
                select job_id,state from tw.recompute r
                where r.tenant_id=m.tenant_id and r.store_id=m.store_id and r.source=m.source
                  and r.starts_at=m.starts_at and r.ends_at=m.ends_at and r.definition=m.definition
                order by r.created_at desc,r.job_id desc limit 1
            ) j on true
            where m.store_id in (:ids) and m.definition=:definition
            order by m.starts_at desc,m.store_id,m.source,m.ends_at limit 21 offset :skip
            """).param("ids",ids).param("definition",Overview.DEFINITION).param("skip",20L*page)
            .query((rs,i) -> new Publication(rs.getObject(1,UUID.class),rs.getString(2),rs.getString(3),
                rs.getTimestamp(4).toInstant(),rs.getTimestamp(5).toInstant(),rs.getBoolean(6),
                rs.getObject(7,UUID.class),rs.getString(8))).list();
    }

    record Ticket(UUID job, String state) {}

    @PostMapping("/{version}")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @Transactional
    Ticket queue(@PathVariable UUID company, @PathVariable UUID version, HttpSession session, Principal user) {
        var actor = authorize(company,user,session);
        var ids = access.stores(actor).stream().map(TenantAccess.Store::id).toList();
        if (ids.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        var input = db.sql("""
            select m.store_id,m.source,m.starts_at,m.ends_at,c.generation
            from tw.metric_version m join tw.input_clock c using(tenant_id,store_id)
            where m.store_id in (:ids) and m.version_id=:version and m.definition=:definition
            """).param("ids",ids).param("version",version).param("definition",Overview.DEFINITION)
            .query((rs,i) -> new Object[]{rs.getObject(1,UUID.class),rs.getString(2),
                rs.getTimestamp(3),rs.getTimestamp(4),rs.getLong(5),Overview.DEFINITION})
            .optional().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        db.sql("""
            insert into tw.recompute(tenant_id,requested_by,store_id,source,starts_at,ends_at,generation,definition)
            values (tw.current_tenant(),?,?,?,?,?,?,?) on conflict do nothing
            """).param(actor.id()).params(input).update();
        var ticket = db.sql("""
            select job_id,state from tw.recompute where store_id=? and source=? and starts_at=? and ends_at=?
              and generation=? and definition=? and state in ('queued','running','succeeded')
            """).params(input).query((rs,i) -> new Ticket(rs.getObject(1,UUID.class),rs.getString(2)))
            .optional().orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT));
        access.audit(actor.id(),"RECOMPUTE_REQUESTED",ticket.job());
        return ticket;
    }
}
