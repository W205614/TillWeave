package io.tillweave.identity;

import java.security.Principal;
import java.util.Map;
import java.util.UUID;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/platform/tenants")
class TenantAdmin {
    private final JdbcClient db;
    private final BCryptPasswordEncoder encoder;
    private final TransactionTemplate tx;

    TenantAdmin(JdbcClient db, BCryptPasswordEncoder encoder, TransactionTemplate tx) {
        this.db = db;
        this.encoder = encoder;
        this.tx = tx;
    }

    record Provision(String name, String login, String password) {}

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, UUID> create(Principal principal, @RequestBody Provision request) {
        requirePlatform(principal);
        if (request.name() == null || request.name().isBlank() || request.name().length() > 100) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        String passwordHash;
        try {
            passwordHash = PlatformSetup.encode(request.login(), request.password(), encoder);
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        UUID tenant = UUID.randomUUID();
        try {
            tx.executeWithoutResult(status -> {
                UUID actor = requirePlatform(principal);
                scope(tenant);
                UUID admin = db.sql("select tw.register_account(?,?)")
                    .params(request.login(), passwordHash).query(UUID.class).single();
                db.sql("insert into tw.tenant(tenant_id,name) values (?,?)")
                    .params(tenant,request.name().strip()).update();
                db.sql("insert into tw.member(tenant_id,account_id,role) values (?,?,'ADMIN')")
                    .params(tenant,admin).update();
                audit(actor, "TENANT_CREATED", tenant);
                audit(actor, "ADMIN_ASSIGNED", admin);
            });
        } catch (DuplicateKeyException conflict) {
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
        return Map.of("tenantId", tenant);
    }

    @PostMapping("/{tenant}/disable")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void disable(Principal principal, @PathVariable UUID tenant) {
        tx.executeWithoutResult(status -> {
            UUID actor = requirePlatform(principal);
            scope(tenant);
            if (db.sql("update tw.tenant set active=false where tenant_id=? and active")
                    .param(tenant).update() == 1) {
                audit(actor, "TENANT_DISABLED", tenant);
            } else if (!db.sql("select exists(select from tw.tenant where tenant_id=?)")
                    .param(tenant).query(Boolean.class).single()) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND);
            }
        });
    }

    private UUID requirePlatform(Principal principal) {
        return db.sql("select tw.platform_actor(?)").param(principal.getName())
            .query(UUID.class).optional().orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN));
    }

    private void scope(UUID tenant) {
        db.sql("select set_config('tw.tenant_id',?,true)").param(tenant.toString()).query(String.class).single();
    }

    private void audit(UUID actor, String action, UUID target) {
        db.sql("insert into tw.audit(tenant_id,actor_id,action,target) values(tw.current_tenant(),?,?,?)")
            .params(actor,action,target).update();
    }
}
