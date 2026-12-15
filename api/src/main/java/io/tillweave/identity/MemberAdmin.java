package io.tillweave.identity;

import java.security.Principal;
import java.util.Map;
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

    MemberAdmin(TenantAccess access, JdbcClient db, TransactionTemplate tx, BCryptPasswordEncoder encoder) {
        this.access = access;
        this.db = db;
        this.tx = tx;
        this.encoder = encoder;
    }

    enum Role { HQ, REGION, ANALYST, MANAGER, DATA, AUDITOR }
    record Assignment(Role role, Set<UUID> regions, Set<UUID> stores, Boolean canExport,
                      Boolean canRecompute, Boolean canImport, Boolean canConfigureRules,
                      Boolean canAssign, Boolean canHandle) {
        Assignment {
            if (role == null || regions == null || stores == null ||
                regions.contains(null) || stores.contains(null) ||
                (Boolean.TRUE.equals(canExport) && (role == Role.DATA || role == Role.AUDITOR)) ||
                ((Boolean.TRUE.equals(canRecompute) || Boolean.TRUE.equals(canImport) ||
                  Boolean.TRUE.equals(canConfigureRules)) && role != Role.DATA) ||
                ((Boolean.TRUE.equals(canAssign) || Boolean.TRUE.equals(canHandle)) &&
                 role != Role.HQ && role != Role.REGION && role != Role.ANALYST) ||
                (role == Role.MANAGER && (!regions.isEmpty() || stores.isEmpty())) ||
                (role == Role.REGION && (regions.isEmpty() || !stores.isEmpty()))) {
                throw new IllegalArgumentException("Invalid grant");
            }
        }
    }
    record Enrollment(String login, String password, UUID existingAccount, Assignment assignment) {}

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    Map<String,UUID> enroll(@PathVariable UUID company, Principal user, HttpSession session,
                            @RequestBody Enrollment request) {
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
                UUID member = request.existingAccount() == null
                    ? db.sql("select tw.register_account(?,?)").params(request.login(),encoded)
                        .query(UUID.class).single()
                    : db.sql("select tw.linkable_account(?)").param(request.existingAccount())
                        .query(UUID.class).optional().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
                var assignment = request.assignment();
                db.sql("""
                    insert into tw.member(tenant_id,account_id,role,can_export,can_recompute,can_import,can_configure_rules,
                                          can_assign,can_handle)
                    values(tw.current_tenant(),?,?,?,?,?,?,?,?)
                    """).params(member,assignment.role().name(),Boolean.TRUE.equals(assignment.canExport()),
                        Boolean.TRUE.equals(assignment.canRecompute()),Boolean.TRUE.equals(assignment.canImport()),
                        Boolean.TRUE.equals(assignment.canConfigureRules()),Boolean.TRUE.equals(assignment.canAssign()),
                        Boolean.TRUE.equals(assignment.canHandle())).update();
                grant(member,request.assignment());
                access.audit(actor.id(),"MEMBER_ENROLLED",member);
                return Map.of("accountId",member);
            });
        } catch (DuplicateKeyException conflict) {
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
    }

    @PostMapping("/{member}/access")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void replace(@PathVariable UUID company, @PathVariable UUID member, Principal user,
                 HttpSession session, @RequestBody Assignment assignment) {
        change(company,member,user,session,assignment);
    }

    @PostMapping("/{member}/revoke")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void revoke(@PathVariable UUID company, @PathVariable UUID member, Principal user, HttpSession session) {
        change(company,member,user,session,null);
    }

    private void change(UUID company, UUID member, Principal user, HttpSession session, Assignment assignment) {
        tx.executeWithoutResult(status -> {
            var actor = access.current(session,user,company);
            actor.require("ADMIN");
            if (member.equals(actor.id())) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN);
            }
            int changed = assignment == null
                ? db.sql("""
                    update tw.member set active=false,can_export=false,can_recompute=false,can_import=false,can_configure_rules=false,
                        can_assign=false,can_handle=false
                    where account_id=? and role<>'ADMIN'
                    """)
                    .param(member).update()
                : db.sql("""
                    update tw.member set active=true,role=?,can_export=?,can_recompute=?,can_import=?,can_configure_rules=?,
                        can_assign=?,can_handle=?
                    where account_id=? and role<>'ADMIN'
                    """)
                    .params(assignment.role().name(),Boolean.TRUE.equals(assignment.canExport()),
                        Boolean.TRUE.equals(assignment.canRecompute()),Boolean.TRUE.equals(assignment.canImport()),
                        Boolean.TRUE.equals(assignment.canConfigureRules()),Boolean.TRUE.equals(assignment.canAssign()),
                        Boolean.TRUE.equals(assignment.canHandle()),member).update();
            if (changed == 0) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND);
            }
            db.sql("delete from tw.region_grant where account_id=?").param(member).update();
            db.sql("delete from tw.store_grant where account_id=?").param(member).update();
            if (assignment != null) {
                grant(member,assignment);
            }
            access.audit(actor.id(),assignment == null ? "MEMBER_REVOKED" : "MEMBER_CHANGED",member);
        });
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
