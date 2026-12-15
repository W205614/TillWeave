package io.tillweave.identity;

import jakarta.servlet.http.HttpSession;
import java.security.Principal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import io.tillweave.identity.TenantAccess.Receipt;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/companies/{company}/organization")
@Transactional
class Organization {
    private final TenantAccess access;
    private final JdbcClient db;

    Organization(TenantAccess access, JdbcClient db) {
        this.access = access;
        this.db = db;
    }

    record Entry(UUID id, String code, String name, String region, LocalDate statisticsStart) {}

    @GetMapping("/{kind:regions|stores}")
    List<Entry> list(@PathVariable UUID company, Principal user, HttpSession session,
                     @RequestParam(defaultValue="") String q, @RequestParam(defaultValue="0") int page,
                     @PathVariable String kind) {
        access.current(session,user,company).require("ADMIN");
        if (q.length()>100 || page<0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        String units = kind.equals("regions") ? """
            select region_id id,code,name,null::text region,null::date statistics_start
            from tw.region where active
            """ : """
            select s.store_id id,s.code,s.name,r.code || ' · ' || r.name region,s.statistics_start
            from tw.store s join tw.region r using (tenant_id,region_id)
            where s.active and r.active
            """;
        return db.sql("select * from (" + units + """
            ) u where strpos(lower(code),lower(:q))>0 or strpos(lower(name),lower(:q))>0
            order by code limit 21 offset :start
            """).param("q",q.strip()).param("start",20L*page)
            .query((rs,i) -> new Entry(rs.getObject(1,UUID.class),rs.getString(2),rs.getString(3),
                rs.getString(4),rs.getObject(5,LocalDate.class))).list();
    }

    record Pending(String store, String source, OffsetDateTime start, OffsetDateTime end, int definition) {}

    @GetMapping("/stale-windows")
    List<Pending> pending(@PathVariable UUID company, Principal user, HttpSession session,
                          @RequestParam(required=false) UUID store, @RequestParam(defaultValue="0") int page) {
        access.current(session,user,company).require("ADMIN");
        if (page<0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return db.sql("""
            select s.code,m.source,m.starts_at,m.ends_at,m.definition
            from tw.latest_metric m join tw.store s using(tenant_id,store_id)
            join tw.region r using(tenant_id,region_id)
            where (?::uuid is null or m.store_id=?) and m.stale and s.active and r.active
            order by m.starts_at desc,m.ends_at,m.source,m.definition,s.code limit 21 offset ?
            """).params(store,store,20L*page)
            .query((rs,i) -> new Pending(rs.getString(1),rs.getString(2),rs.getObject(3,OffsetDateTime.class),
                rs.getObject(4,OffsetDateTime.class),rs.getInt(5))).list();
    }

    record Unit(UUID requestId, String code, String name) {
        Unit {
            if (requestId == null || code == null || !code.matches("[A-Za-z0-9_-]{1,80}") ||
                    name == null || name.isBlank() || name.length() > 100) {
                throw new IllegalArgumentException("Invalid organization");
            }
            name = name.strip();
        }
    }

    @PostMapping("/regions")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String,UUID> region(@PathVariable UUID company, Principal user, HttpSession session,
                            @RequestBody Unit region) {
        var actor = access.current(session,user,company);
        actor.require("ADMIN");
        var receipt = access.change(actor.id(),"REGION_CREATED",region.requestId(),
            region.code()+":"+region.name(),() -> {
                UUID id = db.sql("""
                    insert into tw.region(tenant_id,code,name) values(tw.current_tenant(),?,?)
                    on conflict do nothing returning region_id
                    """).params(region.code(),region.name()).query(UUID.class).optional()
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT));
                return new Receipt(id,1);
            });
        return Map.of("regionId", receipt.target());
    }

    @PostMapping("/regions/{region}/stores")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String,UUID> store(@PathVariable UUID company, @PathVariable UUID region,
                           Principal user, HttpSession session, @RequestBody Unit store) {
        var actor = access.current(session,user,company);
        actor.require("ADMIN");
        db.sql("select region_id from tw.region where region_id=? and active for share")
            .param(region).query(UUID.class).optional()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        var receipt = access.change(actor.id(),"STORE_CREATED",store.requestId(),
            region+":"+store.code()+":"+store.name(),() -> {
                UUID id = db.sql("""
                    insert into tw.store(tenant_id,region_id,code,name) values(tw.current_tenant(),?,?,?)
                    on conflict do nothing returning store_id
                    """).params(region,store.code(),store.name()).query(UUID.class).optional()
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT));
                return new Receipt(id,1);
            });
        return Map.of("storeId", receipt.target());
    }

    record Start(UUID requestId, LocalDate date) {
        Start {
            if (requestId == null || date == null || date.getYear()<1 || date.getYear()>9999) {
                throw new IllegalArgumentException("Invalid start date");
            }
        }
    }

    @PostMapping("/stores/{store}/statistics-start")
    @ResponseStatus(HttpStatus.CREATED)
    Receipt start(@PathVariable UUID company, @PathVariable UUID store,
                  Principal user, HttpSession session, @RequestBody Start input) {
        var actor = access.current(session,user,company);
        actor.require("ADMIN");
        db.sql("""
            select store_id from tw.store s join tw.region r using(tenant_id,region_id)
            where store_id=? and s.active and r.active for share of r
            """).param(store).query(UUID.class).optional()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        return access.change(actor.id(),"STATISTICS_START_SET",input.requestId(),store+":"+input.date(),() -> {
            if (db.sql("""
                update tw.store set statistics_start=? where store_id=? and active and statistics_start is null
                """).params(input.date(),store).update()==0) throw new ResponseStatusException(HttpStatus.CONFLICT);
            return new Receipt(store,1);
        });
    }
}
