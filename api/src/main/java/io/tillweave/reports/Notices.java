package io.tillweave.reports;

import io.tillweave.identity.TenantAccess;
import io.tillweave.identity.TenantAccess.Member;
import io.tillweave.identity.TenantAccess.Store;
import jakarta.servlet.http.HttpSession;
import java.security.Principal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/companies/{company}/notices")
class Notices {
    private final JdbcClient db;
    private final TenantAccess access;

    Notices(JdbcClient db, TenantAccess access) {
        this.db=db;
        this.access=access;
    }

    enum Kind { assigned, overdue, day, week }
    record Notice(Store store, LocalDate day, LocalDate baselineDay, String source, LocalTime start, LocalTime end,
                  Overview.Alert alert, String kind, int version, Instant deadline, Instant readAt) {}
    record Page(List<Store> authorized, long unread, List<Notice> items, boolean more) {}

    // The key follows the assignment, deadline or measure, never a recomputed metric version.
    private static final String EVENTS = """
        with owned as (
            select d.tenant_id,d.alert_id,d.store_id,d.revision,d.source,d.starts_at,d.ends_at,s.code,s.name,
                   m.definition,h.status,h.version,h.effective_at,h.deadline,h.owner_id
            from tw.latest_decline d join tw.store s using(tenant_id,store_id)
            cross join lateral (select * from tw.handling where alert_id=d.alert_id
                                order by version desc limit 1) h
            join tw.decline_evidence ev on ev.tenant_id=d.tenant_id and ev.alert_id=d.alert_id and ev.revision=h.evidence
            join tw.metric_version m on m.tenant_id=ev.tenant_id and m.version_id=ev.current_id
            where d.store_id in (:stores) and d.conclusion='active' and d.ends_at<=statement_timestamp()
                and h.owner_id=:actor and d.alert_id=coalesce(:alert,d.alert_id)
        ), events as (
            select d.*,e.kind,e.event_version from owned d
            cross join lateral (
                select max(a.version) filter(where p.owner_id is distinct from a.owner_id) assigned,
                       -- A transfer back creates a new assignment but not a second alert for the same deadline.
                       min(a.version) filter(where a.deadline=d.deadline) due
                from tw.handling a left join tw.handling p
                    on p.tenant_id=a.tenant_id and p.alert_id=a.alert_id and p.version=a.version-1
                where a.alert_id=d.alert_id and a.operation='ASSIGN' and a.owner_id=d.owner_id
            ) history
            cross join lateral (values ('assigned',history.assigned),
                                       ('overdue',case when d.deadline<=statement_timestamp() then history.due end))
                e(kind,event_version)
            where d.status in ('OPEN','CONFIRMED') and e.event_version is not null
            union all
            select d.*,o.kind,d.version from owned d
            cross join (values ('day',interval '24 hours'),('week',interval '168 hours')) o(kind,delta)
            join tw.metric_version m on m.tenant_id=d.tenant_id and m.store_id=d.store_id
                and m.source=d.source and m.definition=d.definition
                and m.starts_at=d.starts_at+o.delta and m.ends_at=d.ends_at+o.delta
            join tw.input_clock i on i.tenant_id=m.tenant_id and i.store_id=m.store_id and i.generation=m.generation
            where d.status='RESOLVED' and m.starts_at>=d.effective_at and m.ends_at<=statement_timestamp()
              and m.result->'exclusions'='[]'::jsonb
        ), visible as (
            select e.*,r.read_at from events e left join tw.notice_read r
                on r.tenant_id=e.tenant_id and r.recipient_id=e.owner_id and r.alert_id=e.alert_id
                and r.version=e.event_version and r.kind=e.kind
        )
        """;

    private Notice notice(ResultSet rs, String login) throws SQLException {
        var start=rs.getTimestamp("starts_at").toInstant().atZone(Overview.ZONE);
        var day=start.toLocalDate();
        var store=new Store(rs.getObject("store_id",UUID.class),rs.getString("code"),rs.getString("name"));
        var alert=new Overview.Alert(rs.getObject("alert_id",UUID.class),rs.getInt("revision"),"active",
            rs.getString("status"),login,rs.getInt("version"));
        return new Notice(store,day,day.minusWeeks(1),rs.getString("source"),start.toLocalTime(),
            rs.getTimestamp("ends_at").toInstant().atZone(Overview.ZONE).toLocalTime(),alert,
            rs.getString("kind"),rs.getInt("event_version"),Handling.instant(rs,rs.findColumn("deadline")),
            Handling.instant(rs,rs.findColumn("read_at")));
    }

    private Member recipient(HttpSession session, Principal user, UUID company) {
        var actor = access.current(session,user,company);
        if (!actor.handlesAlerts()) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return actor;
    }

    @GetMapping
    @Transactional
    Page list(@PathVariable UUID company, Principal user, HttpSession session,
              @RequestParam(defaultValue="0") int page) {
        var actor=recipient(session,user,company);
        if (page<0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var allowed=access.stores(actor);
        if (allowed.isEmpty()) return new Page(allowed,0,List.of(),false);
        return db.sql(EVENTS+"""
            select t.unread,v.* from (select count(*) unread from visible where read_at is null) t
            left join (
                select * from visible order by starts_at desc,alert_id,kind limit 21 offset :offset
            ) v on true order by starts_at desc,alert_id,kind
            """).param("stores",allowed.stream().map(Store::id).toList()).param("actor",actor.id())
            .param("alert",null,java.sql.Types.OTHER).param("offset",20L*page)
            .query((ResultSetExtractor<Page>) rs -> {
                rs.next();
                long unread=rs.getLong("unread");
                var items=new java.util.ArrayList<Notice>();
                if (rs.getObject("alert_id")!=null) {
                    do {
                        if (items.size()==20) return new Page(allowed,unread,items,true);
                        items.add(notice(rs,user.getName()));
                    } while (rs.next());
                }
                return new Page(allowed,unread,items,false);
            });
    }

    @PostMapping("/{alert}/{version}/{kind}/read")
    @Transactional
    Notice open(@PathVariable UUID company, Principal user, HttpSession session, @PathVariable UUID alert,
                @PathVariable int version, @PathVariable Kind kind, @RequestParam UUID requestId) {
        var actor = recipient(session,user,company);
        var store = Handling.store(db,actor,alert);
        // Serialize with transfers, corrections and new input before rechecking this exact event.
        Handling.lockPublication(db,company,store);
        var item = db.sql(EVENTS+"""
            select * from visible where event_version=:version and kind=:kind
            """).param("stores",List.of(store)).param("actor",actor.id())
            .param("alert",alert).param("version",version).param("kind",kind.name())
            .query((rs,i)->notice(rs,user.getName())).optional()
            .orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND));
        access.change(actor.id(),"NOTICE_READ",requestId,alert+":"+version+":"+kind,()->{
            if (item.readAt()==null) {
                db.sql("""
                    insert into tw.notice_read(tenant_id,recipient_id,alert_id,version,kind)
                    values(tw.current_tenant(),?,?,?,?)
                    """).params(actor.id(),alert,version,kind.name()).update();
            }
            return new TenantAccess.Receipt(alert,version);
        });
        if (item.readAt()!=null) return item;
        var readAt = db.sql("""
            select read_at from tw.notice_read
            where recipient_id=? and alert_id=? and version=? and kind=?
            """).params(actor.id(),alert,version,kind.name()).query((rs,i)->rs.getTimestamp(1).toInstant()).single();
        return new Notice(item.store(),item.day(),item.baselineDay(),item.source(),item.start(),item.end(),
            item.alert(),item.kind(),item.version(),item.deadline(),readAt);
    }
}
