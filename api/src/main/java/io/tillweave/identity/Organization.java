package io.tillweave.identity;

import jakarta.servlet.http.HttpSession;
import java.security.Principal;
import java.util.Map;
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

    record Unit(String code, String name) {
        Unit {
            if (code == null || !code.matches("[A-Za-z0-9_-]{1,80}") ||
                    name == null || name.isBlank() || name.length() > 100) {
                throw new IllegalArgumentException("Invalid organization");
            }
        }
    }

    @PostMapping("/regions")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String,UUID> region(@PathVariable UUID company, Principal user, HttpSession session,
                            @RequestBody Unit region) {
        var actor = access.current(session,user,company);
        actor.require("ADMIN");
        UUID id = db.sql("""
            insert into tw.region(tenant_id,code,name) values(tw.current_tenant(),?,?)
            on conflict do nothing returning region_id
            """).params(region.code(),region.name().strip()).query(UUID.class).optional()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT));
        access.audit(actor.id(), "REGION_CREATED", id);
        return Map.of("regionId", id);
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
        UUID id = db.sql("""
            insert into tw.store(tenant_id,region_id,code,name) values(tw.current_tenant(),?,?,?)
            on conflict do nothing returning store_id
            """).params(region,store.code(),store.name().strip()).query(UUID.class).optional()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT));
        access.audit(actor.id(), "STORE_CREATED", id);
        return Map.of("storeId", id);
    }
}
