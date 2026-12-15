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
@RequestMapping("/api/companies/{company}/declines/{alert}")
class Handling {
    private final TenantAccess access;
    private final JdbcClient db;

    Handling(TenantAccess access, JdbcClient db) {
        this.access = access;
        this.db = db;
    }

    enum Action { ASSIGN, CONFIRM, DISMISS, RESOLVE, CORRECT }
    enum Deadline { KEEP, SET, CLEAR }
    record Command(UUID request, Integer evidence, Integer version, Action operation, UUID owner,
                   String note, Instant effectiveAt, Deadline deadlineAction, Instant deadline) {
        Command {
            if (deadlineAction==null) deadlineAction=Deadline.KEEP;
            if (request==null || evidence==null || evidence<1 || version==null || version<0 ||
                (operation!=Action.ASSIGN && deadlineAction!=Deadline.KEEP) ||
                (deadlineAction==Deadline.SET)!=(deadline!=null) ||
                (deadline!=null && (deadline.getNano()!=0 || deadline.isAfter(Instant.parse("9999-12-31T15:59:59Z")))) ||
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
                 String note, Instant effectiveAt, Instant recorded, Instant deadline,
                 UUID priorOwner, Instant priorDeadline) {}
    record Timeline(UUID actor, boolean canAssign, boolean canHandle, List<Handler> handlers,
                    List<Handler> participants, List<Entry> entries) {}
    record Snapshot(int revision, String conclusion, Instant start) {}

    static UUID store(JdbcClient db, Member actor, UUID alert) {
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

    static void lockPublication(JdbcClient db, UUID company, UUID store) {
        // Same order as Worker publication. The input lock also covers pending deliveries.
        db.sql("select pg_advisory_xact_lock(hashtextextended(?,2))").param(company+":"+store)
            .query((rs,i) -> true).single();
        db.sql("select tw.lock_generation(?)").param(store).query(Long.class).single();
    }

    @GetMapping("/handling")
    @Transactional
    Timeline read(@PathVariable UUID company, @PathVariable UUID alert, Principal user,
                  HttpSession session, @RequestParam(required=false) Integer before) {
        var actor = access.current(session,user,company);
        UUID store = store(db,actor,alert);
        if (before!=null && before<=1) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var entries = db.sql("""
            select h.version,h.evidence,h.actor_id,h.owner_id,h.operation,h.status,h.note,
                   h.effective_at,h.recorded_at,h.deadline,p.owner_id,p.deadline
            from tw.handling h left join tw.handling p on p.tenant_id=h.tenant_id
                and p.alert_id=h.alert_id and p.version=h.version-1
            where h.alert_id=? and h.version<=? order by h.version desc limit 20
            """).params(alert,before==null ? Integer.MAX_VALUE : before-1).query((rs,i) -> {
                return new Entry(rs.getInt(1),rs.getInt(2),rs.getObject(3,UUID.class),
                    rs.getObject(4,UUID.class),rs.getString(5),rs.getString(6),rs.getString(7),
                    instant(rs,8),rs.getTimestamp(9).toInstant(),instant(rs,10),
                    rs.getObject(11,UUID.class),instant(rs,12));
            }).list();
        return new Timeline(actor.id(),actor.canAssign(),actor.handlesAlerts(),
            actor.canAssign() ? handlers(store) : List.of(),
            db.sql("select * from tw.participants(?)").param(alert).query(Handler.class).list(),entries);
    }

    static Instant instant(java.sql.ResultSet rs, int column) throws java.sql.SQLException {
        var value = rs.getObject(column,OffsetDateTime.class);
        return value==null ? null : value.toInstant();
    }

    record Observation(Instant start, String state, UUID version, String net, String change) {}
    record Review(int version, int evidence, int definition, Instant effectiveAt, String originalNet,
                  String updatedNet, Observation nextDay, Observation nextWeek, Observation firstComplete) {}

    @GetMapping("/review")
    @Transactional
    Review review(@PathVariable UUID company, @PathVariable UUID alert, Principal user, HttpSession session,
                  @RequestParam int version, @RequestParam int revision) {
        store(db,access.current(session,user,company),alert);
        // Read the action, its frozen evidence and all subsequent observations at one snapshot.
        return db.sql("""
            with basis as (
                select d.store_id,d.source,d.starts_at,d.ends_at,d.revision,d.conclusion,
                       h.version,h.evidence,h.effective_at,m.definition,m.result->>'net_fen' original,
                       case when d.conclusion<>'pending' then c.result->>'net_fen' end updated
                from tw.latest_decline d
                join lateral (select * from tw.handling where alert_id=d.alert_id
                              order by version desc limit 1) h on true
                join tw.decline_evidence e on e.tenant_id=d.tenant_id and e.alert_id=d.alert_id
                    and e.revision=h.evidence
                join tw.metric_version m on m.tenant_id=e.tenant_id and m.version_id=e.current_id
                join tw.metric_version c on c.tenant_id=d.tenant_id and c.version_id=d.current_id
                where d.alert_id=? and h.status='RESOLVED'
            )
            select a.version,a.evidence,a.definition,a.effective_at,a.original,a.updated,a.revision,
                   point.kind,point.starts_at,v.version_id,v.stale,v.result->>'net_fen',
                   v.result->'exclusions'='[]'::jsonb
            from basis a
            left join lateral (
                select starts_at from tw.metric_version m join tw.input_clock i using(tenant_id,store_id,generation)
                where m.store_id=a.store_id and m.source=a.source and m.definition=a.definition
                  and starts_at>a.starts_at and starts_at>=a.effective_at and m.ends_at<=statement_timestamp()
                  and (starts_at at time zone 'Asia/Shanghai')::time=(a.starts_at at time zone 'Asia/Shanghai')::time
                  and ends_at-starts_at=a.ends_at-a.starts_at and m.result->'exclusions'='[]'::jsonb
                order by starts_at limit 1
            ) first_available on true
            cross join lateral (values (1,a.starts_at+interval '24 hours'),
                                       (7,a.starts_at+interval '168 hours'),
                                       (0,first_available.starts_at)) point(kind,starts_at)
            left join tw.latest_metric v on v.store_id=a.store_id and v.source=a.source
              and v.definition=a.definition and v.starts_at=point.starts_at
              and v.ends_at=point.starts_at+(a.ends_at-a.starts_at) and v.ends_at<=statement_timestamp()
            """).param(alert).query((org.springframework.jdbc.core.ResultSetExtractor<Review>) rs -> {
                if (!rs.next()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
                if (rs.getInt(1)!=version || rs.getInt(7)!=revision) throw conflict();
                int evidence = rs.getInt(2);
                int definition = rs.getInt(3);
                var effective = rs.getTimestamp(4).toInstant();
                var original = Declines.yuan(rs.getString(5));
                var updated = rs.getString(6);
                var observations = new java.util.HashMap<Integer,Observation>();
                do {
                    if (rs.getTimestamp(9)==null) continue;
                    var start = rs.getTimestamp(9).toInstant();
                    UUID id = rs.getObject(10,UUID.class);
                    String state = start.isBefore(effective) ? "before_effective" :
                        id==null ? "waiting" : rs.getBoolean(11) ? "stale" :
                        !rs.getBoolean(13) ? "incomplete" : "complete";
                    String net = state.equals("complete") ? rs.getString(12) : null;
                    String change = net!=null && updated!=null ?
                        Overview.yuan(new java.math.BigInteger(net).subtract(new java.math.BigInteger(updated))) : null;
                    observations.put(rs.getInt(8),new Observation(start,state,id,Declines.yuan(net),change));
                } while (rs.next());
                return new Review(version,evidence,definition,effective,original,Declines.yuan(updated),
                    observations.get(1),observations.get(7),observations.get(0));
            });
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
    record Previous(int version, String status, UUID owner, Instant deadline) {}

    private Instant assignedDeadline(Previous previous, Command request) {
        if (previous.owner()!=null && request.note().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        return switch (request.deadlineAction()) {
            case KEEP -> previous.deadline();
            case CLEAR -> {
                if (previous.deadline()==null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
                yield null;
            }
            case SET -> {
                if (!db.sql("select clock_timestamp() < ?").param(request.deadline().atOffset(java.time.ZoneOffset.UTC))
                        .query(Boolean.class).single()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
                yield request.deadline();
            }
        };
    }

    @PostMapping("/handling")
    @Transactional
    Receipt apply(@PathVariable UUID company, @PathVariable UUID alert, Principal user,
                  HttpSession session, @RequestBody Command request) {
        var actor = access.current(session,user,company);
        UUID store = store(db,actor,alert);
        boolean assign = request.operation()==Action.ASSIGN;
        if (assign ? !actor.canAssign() : !actor.handlesAlerts() || !actor.id().equals(request.owner())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }

        lockPublication(db,company,store);
        var replay = db.sql("""
            select version,evidence,owner_id,operation,status,note,effective_at,deadline_action,deadline
            from tw.handling where alert_id=? and actor_id=? and request_id=?
            """).params(alert,actor.id(),request.request()).query((rs,i) -> {
                if (rs.getInt(1)-1!=request.version() || rs.getInt(2)!=request.evidence()
                    || !request.owner().equals(rs.getObject(3)) || !request.operation().name().equals(rs.getString(4))
                    || !request.note().equals(rs.getString(6))
                    || !Objects.equals(request.effectiveAt(),instant(rs,7))
                    || !request.deadlineAction().name().equals(rs.getString(8))
                    || request.deadlineAction()==Deadline.SET && !request.deadline().equals(instant(rs,9))) {
                    throw conflict();
                }
                return new Receipt(rs.getInt(1),rs.getString(5));
            }).optional();
        if (replay.isPresent()) return replay.get();

        var evidence = db.sql("select revision,conclusion,starts_at from tw.latest_decline where alert_id=?")
            .param(alert).query((rs,i) -> new Snapshot(rs.getInt(1),rs.getString(2),rs.getTimestamp(3).toInstant()))
            .single();
        var previous = db.sql("""
            select version,status,owner_id,deadline from tw.handling
            where alert_id=? order by version desc limit 1
            """).param(alert).query((rs,i) -> new Previous(rs.getInt(1),rs.getString(2),
                rs.getObject(3,UUID.class),instant(rs,4))).optional().orElse(new Previous(0,"OPEN",null,null));
        if (!evidence.conclusion().equals("active") || evidence.revision()!=request.evidence()
            || previous.version()!=request.version()) throw conflict();
        if (request.effectiveAt()!=null && request.effectiveAt().isBefore(evidence.start())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        var status = transition(previous.status(),request.operation());
        Instant deadline = previous.deadline();
        if (assign) {
            if (handlers(store).stream().noneMatch(h -> h.id().equals(request.owner()))) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND);
            }
            deadline = assignedDeadline(previous,request);
        } else if (previous.owner()!=null && !previous.owner().equals(actor.id())) {
            throw conflict();
        }
        int version = previous.version()+1;
        db.sql("""
            insert into tw.handling(tenant_id,alert_id,version,evidence,actor_id,request_id,
                                    operation,status,owner_id,note,effective_at,deadline_action,deadline)
            values(tw.current_tenant(),?,?,?,?,?,?,?,?,?,?,?,?)
            """).params(alert,version,request.evidence(),actor.id(),request.request(),
                request.operation().name(),status,request.owner(),request.note())
            .param(10,request.effectiveAt()==null ? null : request.effectiveAt().atOffset(java.time.ZoneOffset.UTC),
                java.sql.Types.TIMESTAMP_WITH_TIMEZONE)
            .param(11,request.deadlineAction().name())
            .param(12,deadline==null ? null : deadline.atOffset(java.time.ZoneOffset.UTC),
                java.sql.Types.TIMESTAMP_WITH_TIMEZONE).update();
        access.audit(actor.id(),"DECLINE_"+request.operation(),alert,request.request());
        return new Receipt(version,status);
    }
}
