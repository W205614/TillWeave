package io.tillweave.identity;

import java.security.Principal;
import java.util.Map;
import java.util.List;
import java.util.TreeSet;
import io.tillweave.identity.TenantAccess.Receipt;
import tools.jackson.databind.json.JsonMapper;
import java.util.Set;
import java.util.UUID;
import jakarta.servlet.http.HttpSession;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/companies/{company}/members")
class MemberAdmin {
    private final TenantAccess access;
    private final JdbcClient db;
    private final TransactionTemplate tx;
    private final BCryptPasswordEncoder encoder;
    private final JsonMapper json;

    MemberAdmin(TenantAccess access, JdbcClient db, TransactionTemplate tx, BCryptPasswordEncoder encoder, JsonMapper json) {
        this.json = json;
        this.access = access;
        this.db = db;
        this.tx = tx;
        this.encoder = encoder;
    }

    enum Role { HQ, REGION, ANALYST, MANAGER, DATA, AUDITOR }
    record Assignment(Role role, Set<UUID> regions, Set<UUID> stores, Boolean canExport,
                      Boolean canRecompute, Boolean canImport, Boolean canConfigureRules,
                      Boolean canAssign, Boolean canHandle, Boolean canPublishTargets, Boolean canSelectWindows) {
        Assignment {
            if (role == null || regions == null || stores == null ||
                regions.contains(null) || stores.contains(null) ||
                (Boolean.TRUE.equals(canPublishTargets) && role != Role.HQ) ||
                (Boolean.TRUE.equals(canSelectWindows) && role != Role.DATA) ||
                (Boolean.TRUE.equals(canExport) && (role == Role.DATA || role == Role.AUDITOR)) ||
                ((Boolean.TRUE.equals(canRecompute) || Boolean.TRUE.equals(canImport) ||
                  Boolean.TRUE.equals(canConfigureRules)) && role != Role.DATA) ||
                ((Boolean.TRUE.equals(canAssign) || Boolean.TRUE.equals(canHandle)) &&
                 role != Role.HQ && role != Role.REGION && role != Role.ANALYST) ||
                (role == Role.MANAGER && (!regions.isEmpty() || stores.isEmpty())) ||
                (role == Role.REGION && (regions.isEmpty() || !stores.isEmpty()))) {
                throw new IllegalArgumentException("Invalid grant");
            }
            regions = new TreeSet<>(regions);
            stores = new TreeSet<>(stores);
        }
    }
    record Enrollment(String login, String password, UUID existingAccount, Assignment assignment) {}

    record Entry(UUID id, String login, String role, boolean active, long version, TenantAccess.Store[] regions,
                 TenantAccess.Store[] stores, boolean canExport, boolean canRecompute, boolean canImport,
                 boolean canConfigureRules, boolean canAssign, boolean canHandle,
                 boolean canPublishTargets, boolean canSelectWindows) {}

    @GetMapping
    List<Entry> list(@PathVariable UUID company, Principal user, HttpSession session,
                     @RequestParam(defaultValue="") String q, @RequestParam(defaultValue="0") int page) {
        if (q.length()>64 || page<0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return tx.execute(status -> {
            access.current(session,user,company).require("ADMIN");
            return db.sql("""
                select account_id,login,role,active,version,
                    coalesce((select jsonb_agg(jsonb_build_object('id',r.region_id,'code',r.code,'name',r.name) order by r.code)
                        from tw.region_grant g join tw.region r using(tenant_id,region_id)
                        where g.account_id=m.account_id),'[]'),
                    coalesce((select jsonb_agg(jsonb_build_object('id',s.store_id,'code',s.code,'name',s.name) order by s.code)
                        from tw.store_grant g join tw.store s using(tenant_id,store_id)
                        where g.account_id=m.account_id),'[]'),
                    can_export,can_recompute,can_import,can_configure_rules,can_assign,can_handle,
                    can_publish_targets,can_select_windows
                from tw.member m join tw.member_logins() using(account_id)
                where strpos(login,lower(:q))>0 or account_id::text=lower(:q)
                order by login limit 21 offset :start
                """).param("q",q.strip()).param("start",20L*page)
                .query((rs,i) -> new Entry(rs.getObject(1,UUID.class),rs.getString(2),rs.getString(3),
                    rs.getBoolean(4),rs.getLong(5),json.readValue(rs.getString(6),TenantAccess.Store[].class),
                    json.readValue(rs.getString(7),TenantAccess.Store[].class),rs.getBoolean(8),rs.getBoolean(9),
                    rs.getBoolean(10),rs.getBoolean(11),rs.getBoolean(12),rs.getBoolean(13),
                    rs.getBoolean(14),rs.getBoolean(15))).list();
        });
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    Map<String,UUID> enroll(@PathVariable UUID company, Principal user, HttpSession session,
                            @RequestParam UUID requestId, @RequestBody Enrollment request) {
        if (request.assignment() == null || (request.existingAccount() != null &&
                (request.login() != null || request.password() != null))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        tx.executeWithoutResult(status -> access.current(session,user,company).require("ADMIN"));
        String encoded;
        try {
            encoded = request.existingAccount() == null
                ? PlatformSetup.encode(request.login(),request.password(),encoder) : null;
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        try {
            return tx.execute(status -> {
                var actor = access.current(session,user,company);
                actor.require("ADMIN");
                var input = request.login()+":"+request.existingAccount()+":"+json.writeValueAsString(request.assignment());
                var receipt = access.change(actor.id(),"MEMBER_ENROLLED",requestId,input,() -> {
                    UUID member = request.existingAccount() == null
                        ? db.sql("select tw.register_account(?,?)").params(request.login(),encoded)
                            .query(UUID.class).single()
                        : db.sql("select tw.linkable_account(?)").param(request.existingAccount())
                            .query(UUID.class).optional().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
                    var assignment = request.assignment();
                    db.sql("""
                        insert into tw.member(tenant_id,account_id,role,can_export,can_recompute,can_import,can_configure_rules,
                                              can_assign,can_handle,can_publish_targets,can_select_windows)
                        values(tw.current_tenant(),?,?,?,?,?,?,?,?,?,?)
                        """).params(member,assignment.role().name(),Boolean.TRUE.equals(assignment.canExport()),
                            Boolean.TRUE.equals(assignment.canRecompute()),Boolean.TRUE.equals(assignment.canImport()),
                            Boolean.TRUE.equals(assignment.canConfigureRules()),Boolean.TRUE.equals(assignment.canAssign()),
                            Boolean.TRUE.equals(assignment.canHandle()),Boolean.TRUE.equals(assignment.canPublishTargets()),
                            Boolean.TRUE.equals(assignment.canSelectWindows())).update();
                    grant(member,request.assignment());
                    return new Receipt(member,1);
                });
                // Do not include a password (or a fast password digest) in the audit fingerprint.
                if (encoded != null) {
                    String hash = db.sql("select password_hash from tw.login_account(?)").param(request.login())
                        .query(String.class).single();
                    if (!encoded.equals(hash) && !encoder.matches(request.password(),hash)) {
                        throw new ResponseStatusException(HttpStatus.CONFLICT);
                    }
                }
                return Map.of("accountId",receipt.target());
            });
        } catch (DuplicateKeyException conflict) {
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
    }

    @PostMapping("/{member}/access")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void replace(@PathVariable UUID company, @PathVariable UUID member, Principal user,
                 HttpSession session, @RequestParam UUID requestId, @RequestParam long version,
                 @RequestBody Assignment assignment) {
        change(company,member,user,session,assignment,requestId,version);
    }

    @PostMapping("/{member}/revoke")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void revoke(@PathVariable UUID company, @PathVariable UUID member, Principal user, HttpSession session,
                @RequestParam UUID requestId, @RequestParam long version) {
        change(company,member,user,session,null,requestId,version);
    }

    private void change(UUID company, UUID member, Principal user, HttpSession session, Assignment assignment,
                        UUID requestId, long version) {
        if (version<1) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        tx.executeWithoutResult(status -> {
            var actor = access.current(session,user,company);
            actor.require("ADMIN");
            if (member.equals(actor.id())) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN);
            }
            String action = assignment == null ? "MEMBER_REVOKED" : "MEMBER_CHANGED";
            String input = member+":"+version+":"+json.writeValueAsString(assignment);
            access.change(actor.id(),action,requestId,input,() -> replaceAccess(member,assignment,version));
        });
    }

    private Receipt replaceAccess(UUID member, Assignment assignment, long version) {
        long actual = db.sql("select version from tw.member where account_id=? and role<>'ADMIN' for update")
            .param(member).query(Long.class).optional().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (version!=actual) throw new ResponseStatusException(HttpStatus.CONFLICT);
        if (assignment == null) {
            db.sql("""
                update tw.member set active=false,version=version+1,can_export=false,can_recompute=false,
                    can_import=false,can_configure_rules=false,can_assign=false,can_handle=false,
                    can_publish_targets=false,can_select_windows=false where account_id=?
                """).param(member).update();
        } else {
            db.sql("""
                update tw.member set active=true,version=version+1,role=?,can_export=?,can_recompute=?,
                    can_import=?,can_configure_rules=?,can_assign=?,can_handle=?,
                    can_publish_targets=?,can_select_windows=? where account_id=?
                """).params(assignment.role().name(),Boolean.TRUE.equals(assignment.canExport()),
                    Boolean.TRUE.equals(assignment.canRecompute()),Boolean.TRUE.equals(assignment.canImport()),
                    Boolean.TRUE.equals(assignment.canConfigureRules()),Boolean.TRUE.equals(assignment.canAssign()),
                    Boolean.TRUE.equals(assignment.canHandle()),Boolean.TRUE.equals(assignment.canPublishTargets()),
                    Boolean.TRUE.equals(assignment.canSelectWindows()),member).update();
        }
        db.sql("delete from tw.region_grant where account_id=?").param(member).update();
        db.sql("delete from tw.store_grant where account_id=?").param(member).update();
        if (assignment != null) grant(member,assignment);
        return new Receipt(member,version+1);
    }

    private void grant(UUID member, Assignment assignment) {
        if (!assignment.regions().isEmpty()) {
            int added = db.sql("""
                insert into tw.region_grant select tenant_id,:member,region_id from tw.region
                where region_id in (:ids) and active for share
                """).param("member",member).param("ids",assignment.regions()).update();
            if (added != assignment.regions().size()) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND);
            }
        }
        if (!assignment.stores().isEmpty()) {
            int added = db.sql("""
                insert into tw.store_grant select tenant_id,:member,store_id from tw.store s
                join tw.region r using (tenant_id,region_id)
                where store_id in (:ids) and s.active and r.active for share
                """).param("member",member).param("ids",assignment.stores()).update();
            if (added != assignment.stores().size()) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND);
            }
        }
    }
}
