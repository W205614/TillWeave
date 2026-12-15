package io.tillweave.identity;

import java.security.Principal;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import jakarta.servlet.http.HttpSession;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
public class TenantAccess {
    public record Member(UUID id, String role, boolean canExport, boolean canRecompute, boolean canImport, boolean canConfigureRules,
                         boolean canAssign, boolean canHandle, boolean canPublishTargets, boolean canSelectWindows) {
        public boolean handlesAlerts() {
            return role.equals("MANAGER") || canHandle;
        }

        public void require(String... roles) {
            if (!List.of(roles).contains(role)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN);
            }
        }
    }
    public record Store(UUID id, String code, String name) {}

    private final JdbcClient db;

    public TenantAccess(JdbcClient db) {
        this.db = db;
    }

    public Member current(HttpSession session, Principal user, UUID tenant) {
        if (!tenant.equals(session.getAttribute("company"))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        return resolve(user, tenant);
    }

    Member resolve(Principal user, UUID tenant) {
        db.sql("select set_config('tw.tenant_id',?,true)").param(tenant.toString()).query(String.class).single();
        return db.sql("""
            select m.account_id,m.role,m.can_export,m.can_recompute,m.can_import,m.can_configure_rules,m.can_assign,m.can_handle,
                   m.can_publish_targets,m.can_select_windows
            from tw.member m join tw.tenant t using(tenant_id)
            where m.account_id=tw.active_account(?) and m.active and t.active for share of t,m
            """).param(user.getName())
            .query((row,i) -> new Member(row.getObject(1, UUID.class),row.getString(2),
                row.getBoolean(3),row.getBoolean(4),row.getBoolean(5),row.getBoolean(6),
                row.getBoolean(7),row.getBoolean(8),row.getBoolean(9),row.getBoolean(10)))
            .optional().orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN));
    }

    public List<Store> stores(Member actor) {
        return db.sql("""
            select s.store_id,s.code,s.name from tw.store s join tw.region r using(tenant_id,region_id)
            where s.active and r.active and (
                exists(select from tw.region_grant g where g.account_id=? and g.region_id=s.region_id)
                or exists(select from tw.store_grant g where g.account_id=? and g.store_id=s.store_id))
            order by s.code
            """).params(actor.id(), actor.id())
            .query((rs,i) -> new Store(rs.getObject(1,UUID.class),rs.getString(2),rs.getString(3))).list();
    }

    public record Receipt(UUID target, long version) {}

    // Call inside the authorized transaction. Canonical input must exclude credentials.
    public Receipt change(UUID actor, String action, UUID request, String input, Supplier<Receipt> write) {
        db.sql("""
            select pg_advisory_xact_lock(hashtextextended(tw.current_tenant()::text || ? || ?, 0))
            """).params(actor.toString(),request.toString()).query((row,i) -> true).single();
        var previous = db.sql("""
            select target,result_version,action=? and request_digest=sha256(convert_to(?,'UTF8'))
            from tw.audit where actor_id=? and request_id=? and request_digest is not null
            """).params(action,input,actor,request).query((row,i) -> {
                if (!row.getBoolean(3)) throw new ResponseStatusException(HttpStatus.CONFLICT);
                return new Receipt(row.getObject(1,UUID.class),row.getLong(2));
            }).optional();
        if (previous.isPresent()) return previous.get();
        var result = write.get();
        db.sql("""
            insert into tw.audit(tenant_id,actor_id,action,target,request_id,request_digest,result_version)
            values(tw.current_tenant(),?,?,?,?,sha256(convert_to(?,'UTF8')),?)
            """).params(actor,action,result.target(),request,input,result.version()).update();
        return result;
    }

    public void audit(UUID actor, String action, UUID target) {
        audit(actor,action,target,null);
    }

    public void audit(UUID actor, String action, UUID target, UUID request) {
        db.sql("insert into tw.audit(tenant_id,actor_id,action,target,request_id) values(tw.current_tenant(),?,?,?,?)")
            .params(actor,action,target,request).update();
    }
}
