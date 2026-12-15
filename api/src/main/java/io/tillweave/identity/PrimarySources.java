package io.tillweave.identity;

import jakarta.servlet.http.HttpSession;
import java.security.Principal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/companies/{company}/organization/stores/{store}/primary-sources")
@Transactional
class PrimarySources {
    private final TenantAccess access;
    private final JdbcClient db;

    PrimarySources(TenantAccess access, JdbcClient db) {
        this.access = access;
        this.db = db;
    }

    enum Inventory { NONE, SNAPSHOT, CHANGES }
    record Change(UUID requestId, Integer version, LocalDate effectiveDate, String source, Inventory inventory) {
        Change {
            if (requestId==null || version==null || version<0 || effectiveDate==null || effectiveDate.getYear()<1
                    || effectiveDate.getYear()>9999 || source==null || !source.matches("[A-Za-z0-9_-]{1,80}")
                    || inventory==null) throw new IllegalArgumentException("Invalid primary source");
        }
    }
    record Revision(int version, LocalDate effectiveDate, String source, String inventory, OffsetDateTime createdAt) {}

    @GetMapping
    List<Revision> revisions(@PathVariable UUID company, @PathVariable UUID store, Principal user,
                             HttpSession session, @RequestParam(defaultValue="0") int page) {
        access.current(session,user,company).require("ADMIN");
        if (page<0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return db.sql("""
            select p.version,p.effective_date,p.source,p.inventory,p.created_at
            from tw.primary_source p join tw.store s using(tenant_id,store_id)
            join tw.region r using(tenant_id,region_id)
            where p.store_id=? and s.active and r.active
            order by p.version desc limit 21 offset ?
            """).params(store,20L*page).query(Revision.class).list();
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    TenantAccess.Receipt save(@PathVariable UUID company, @PathVariable UUID store, Principal user,
                              HttpSession session, @RequestBody Change input) {
        var actor = access.current(session,user,company);
        actor.require("ADMIN");
        db.sql("""
            select s.store_id from tw.store s join tw.region r using(tenant_id,region_id)
            where s.store_id=? and s.active and r.active for share of r for update of s
            """).param(store).query(UUID.class).optional()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        return access.change(actor.id(),"PRIMARY_SOURCE_SET",input.requestId(),
            store+":"+input.version()+":"+input.effectiveDate()+":"+input.source()+":"+input.inventory(),() -> {
                int version = db.sql("""
                    insert into tw.primary_source(tenant_id,store_id,version,effective_date,source,inventory,actor_id)
                    select tw.current_tenant(),:store,:version+1,:day,:source,:inventory,:actor
                    where :version=(select coalesce(max(version),0) from tw.primary_source where store_id=:store)
                      and (:version=0 or :day>(clock_timestamp() at time zone 'Asia/Shanghai')::date)
                    on conflict do nothing returning version
                    """).param("store",store).param("version",input.version()).param("day",input.effectiveDate())
                    .param("source",input.source()).param("inventory",input.inventory().name()).param("actor",actor.id())
                    .query(Integer.class).optional().orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT));
                return new TenantAccess.Receipt(store,version);
            });
    }
}
