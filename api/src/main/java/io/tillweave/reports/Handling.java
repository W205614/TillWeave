package io.tillweave.reports;

import io.tillweave.identity.TenantAccess;
import io.tillweave.identity.TenantAccess.Member;
import jakarta.servlet.http.HttpSession;
import java.security.Principal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/companies/{company}/declines/{alert}/handling")
class Handling {
    private final TenantAccess access;
    private final JdbcClient db;

    Handling(TenantAccess access, JdbcClient db) {
        this.access = access;
        this.db = db;
    }

    enum Action { ASSIGN, CONFIRM, DISMISS, RESOLVE, CORRECT }
    record Command(UUID request, Integer evidence, Integer version, Action operation, UUID owner,
                   String note, Instant effectiveAt) {
        Command {
            if (request==null || evidence==null || evidence<1 || version==null || version<0 ||
                operation==null || owner==null || note==null || note.length()>500 || note.indexOf(0)>=0 ||
                (note.isBlank() && operation!=Action.ASSIGN && operation!=Action.CONFIRM) ||
                ((operation==Action.RESOLVE || operation==Action.CORRECT) != (effectiveAt!=null)) ||
                (effectiveAt!=null && (effectiveAt.getNano()!=0 || effectiveAt.isBefore(Instant.parse("0001-01-01T00:00:00Z"))
                    || effectiveAt.isAfter(Instant.parse("9999-12-31T15:59:59Z"))))) {
                throw new IllegalArgumentException("Invalid handling request");
            }
            note = note.strip();
        }
    }
    record Handler(UUID id, String login) {}
    record Entry(int version, int evidence, UUID actor, UUID owner, String operation, String status,
                 String note, Instant effectiveAt, Instant recorded) {}
    record Timeline(UUID actor, boolean canAssign, boolean canHandle, List<Handler> handlers,
                    List<Handler> participants, List<Entry> entries) {}
    record Snapshot(int revision, String conclusion, Instant start) {}

    private UUID store(Member actor, UUID alert) {
        actor.require("MANAGER","HQ","REGION","ANALYST");
        return db.sql("""
            select s.store_id from tw.decline d
            join tw.store s using(tenant_id,store_id) join tw.region r using(tenant_id,region_id)
            where d.alert_id=? and s.active and r.active and (
                exists(select from tw.region_grant g where g.account_id=? and g.region_id=s.region_id)
                or exists(select from tw.store_grant g where g.account_id=? and g.store_id=s.store_id))
            for share of s,r
            """).params(alert,actor.id(),actor.id()).query(UUID.class).optional()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    private List<Handler> handlers(UUID store) {
        return db.sql("select * from tw.handlers(?)").param(store).query(Handler.class).list();
    }

    private boolean canHandle(Member actor) {
        return actor.role().equals("MANAGER") || actor.canHandle();
    }

    @GetMapping
    @Transactional
    Timeline read(@PathVariable UUID company, @PathVariable UUID alert, Principal user,
                  HttpSession session, @RequestParam(required=false) Integer before) {
        var actor = access.current(session,user,company);
        UUID store = store(actor,alert);
        if (before!=null && before<=1) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var entries = db.sql("""
            select version,evidence,actor_id as actor,owner_id as owner,operation,status,note,
                   effective_at,recorded_at as recorded
            from tw.handling where alert_id=? and version<=? order by version desc limit 20
            """).params(alert,before==null ? Integer.MAX_VALUE : before-1).query((rs,i) -> {
                var effective = rs.getObject(8,OffsetDateTime.class);
                return new Entry(rs.getInt(1),rs.getInt(2),rs.getObject(3,UUID.class),
                    rs.getObject(4,UUID.class),rs.getString(5),rs.getString(6),rs.getString(7),
                    effective==null ? null : effective.toInstant(),rs.getTimestamp(9).toInstant());
            }).list();
        return new Timeline(actor.id(),actor.canAssign(),canHandle(actor),
            actor.canAssign() ? handlers(store) : List.of(),
            db.sql("select * from tw.participants(?)").param(alert).query(Handler.class).list(),entries);
    }

    private static ResponseStatusException conflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT);
    }

    private String transition(String status, Action action) {
        boolean open = status.equals("OPEN");
        boolean confirmed = status.equals("CONFIRMED");
        String next = switch (action) {
            case ASSIGN -> open || confirmed ? status : null;
            case CONFIRM -> open ? "CONFIRMED" : null;
            case DISMISS -> open || confirmed ? "DISMISSED" : null;
            case RESOLVE -> confirmed ? "RESOLVED" : null;
            case CORRECT -> status.equals("RESOLVED") ? "RESOLVED" : null;
        };
        if (next==null) throw conflict();
        return next;
    }

    record Receipt(int version, String status) {}
    record Previous(int version, String status, UUID owner) {}

    @PostMapping
    @Transactional
    Receipt apply(@PathVariable UUID company, @PathVariable UUID alert, Principal user,
                  HttpSession session, @RequestBody Command request) {
        var actor = access.current(session,user,company);
        UUID store = store(actor,alert);
        boolean assign = request.operation()==Action.ASSIGN;
        if (assign ? !actor.canAssign() : !canHandle(actor) || !actor.id().equals(request.owner())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }

        // Same order as Worker publication. The input lock also covers pending deliveries.
        db.sql("select pg_advisory_xact_lock(hashtextextended(?,2))").param(company+":"+store)
            .query((rs,i) -> true).single();
        db.sql("select tw.lock_generation(?)").param(store).query(Long.class).single();
        var replay = db.sql("""
            select version,evidence,owner_id,operation,status,note,effective_at
            from tw.handling where alert_id=? and actor_id=? and request_id=?
            """).params(alert,actor.id(),request.request()).query((rs,i) -> {
                var effective = rs.getObject(7,OffsetDateTime.class);
                if (rs.getInt(1)-1!=request.version() || rs.getInt(2)!=request.evidence()
                    || !request.owner().equals(rs.getObject(3)) || !request.operation().name().equals(rs.getString(4))
                    || !request.note().equals(rs.getString(6))
                    || !Objects.equals(request.effectiveAt(),effective==null ? null : effective.toInstant())) {
                    throw conflict();
                }
                return new Receipt(rs.getInt(1),rs.getString(5));
            }).optional();
        if (replay.isPresent()) return replay.get();

        var evidence = db.sql("select revision,conclusion,starts_at from tw.latest_decline where alert_id=?")
            .param(alert).query((rs,i) -> new Snapshot(rs.getInt(1),rs.getString(2),rs.getTimestamp(3).toInstant()))
            .single();
        var previous = db.sql("""
            select version,status,owner_id as owner from tw.handling
            where alert_id=? order by version desc limit 1
            """).param(alert).query(Previous.class).optional().orElse(new Previous(0,"OPEN",null));
        if (!evidence.conclusion().equals("active") || evidence.revision()!=request.evidence()
            || previous.version()!=request.version()) throw conflict();
        if (request.effectiveAt()!=null && request.effectiveAt().isBefore(evidence.start())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        var status = transition(previous.status(),request.operation());
        if (assign) {
            if (handlers(store).stream().noneMatch(h -> h.id().equals(request.owner()))) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND);
            }
        } else if (previous.owner()!=null && !previous.owner().equals(actor.id())) {
            throw conflict();
        }
        int version = previous.version()+1;
        db.sql("""
            insert into tw.handling(tenant_id,alert_id,version,evidence,actor_id,request_id,
                                    operation,status,owner_id,note,effective_at)
            values(tw.current_tenant(),?,?,?,?,?,?,?,?,?,?)
            """).params(alert,version,request.evidence(),actor.id(),request.request(),
                request.operation().name(),status,request.owner(),request.note())
            .param(10,request.effectiveAt()==null ? null : request.effectiveAt().atOffset(java.time.ZoneOffset.UTC),
                java.sql.Types.TIMESTAMP_WITH_TIMEZONE).update();
        access.audit(actor.id(),"DECLINE_"+request.operation(),alert,request.request());
        return new Receipt(version,status);
    }
}
