package io.tillweave.reports;

import io.tillweave.identity.TenantAccess;
import io.tillweave.identity.TenantAccess.Store;
import jakarta.servlet.http.HttpSession;
import java.security.Principal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/companies/{company}/declines/tasks")
class Tasks {
    private final JdbcClient db;
    private final TenantAccess access;

    Tasks(JdbcClient db, TenantAccess access) {
        this.db = db;
        this.access = access;
    }

    enum Bucket { open, today, past, review }
    record Task(Store store, LocalDate day, LocalDate baselineDay, String source, LocalTime start,
                LocalTime end, Overview.Alert alert, String difference, boolean today,
                LocalDate firstComplete, boolean nextDay, boolean nextWeek,
                java.time.Instant deadline, boolean overdue, boolean needsAssignment) {}
    record Page(List<Store> authorized, List<Task> items, boolean more) {}

    @GetMapping
    @Transactional
    Page list(@PathVariable UUID company, Principal user, HttpSession session,
              @RequestParam(defaultValue="open") Bucket bucket,
              @RequestParam(required=false) LocalDate day, @RequestParam(required=false) UUID store,
              @RequestParam(defaultValue="") String owner, @RequestParam(defaultValue="") String status,
              @RequestParam(defaultValue="0") int page) {
        var actor = access.current(session,user,company);
        actor.require("MANAGER","REGION","HQ","ANALYST");
        if (page<0 || owner.length()>64 || !List.of("","OPEN","CONFIRMED").contains(status)
                || day!=null && (day.getYear()<1 || day.getYear()>9999)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        var allowed = access.stores(actor);
        var ids = allowed.stream().map(Store::id).toList();
        if (store!=null && !ids.contains(store)) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        if (ids.isEmpty()) return new Page(allowed,List.of(),false);
        // Use the latest action and current evidence together. A review needs an eligible observation,
        // not just elapsed calendar time since the action.
        var items = db.sql("""
            with visible as (
                select d.*,s.code,s.name,coalesce(h.version,0) as version,h.owner_id,h.effective_at,h.deadline,
                       coalesce(h.status,'OPEN') as status,
                       (d.starts_at at time zone 'Asia/Shanghai')::date as day,
                       (statement_timestamp() at time zone 'Asia/Shanghai')::date as today
                from tw.latest_decline d join tw.store s using(tenant_id,store_id)
                left join lateral (select * from tw.handling where alert_id=d.alert_id
                                   order by version desc limit 1) h on true
                where d.store_id in (:stores) and d.conclusion='active' and d.ends_at<=statement_timestamp()
                  and (:allOwners or h.owner_id is null or h.owner_id=:actor)
            )
            select d.store_id,d.code,d.name,d.day,d.source,
                   (d.starts_at at time zone 'Asia/Shanghai')::time,(d.ends_at at time zone 'Asia/Shanghai')::time,
                   d.alert_id,d.revision,d.status,p.login,d.version,
                   (c.result->>'net_fen')::numeric-(b.result->>'net_fen')::numeric,d.day=d.today,
                   (o.first_at at time zone 'Asia/Shanghai')::date,o.next_day,o.next_week,
                   d.deadline,d.status in ('OPEN','CONFIRMED') and d.deadline<=statement_timestamp(),
                   case when :assign and d.owner_id is not null and d.status in ('OPEN','CONFIRMED')
                        then not exists(select from tw.handlers(d.store_id) where id=d.owner_id)
                        else false end
            from visible d
            join tw.metric_version c on c.tenant_id=d.tenant_id and c.version_id=d.current_id
            join tw.metric_version b on b.tenant_id=d.tenant_id and b.version_id=d.baseline_id
            left join lateral (select login from tw.participants(d.alert_id) where id=d.owner_id) p on true
            left join lateral (
                select min(m.starts_at) first_at,bool_or(m.starts_at=d.starts_at+interval '24 hours') next_day,
                       bool_or(m.starts_at=d.starts_at+interval '168 hours') next_week
                from tw.metric_version m join tw.input_clock i using(tenant_id,store_id,generation)
                where :bucket='review' and m.store_id=d.store_id and m.source=d.source and m.definition=c.definition
                  and m.starts_at>d.starts_at and m.starts_at>=d.effective_at and m.ends_at<=statement_timestamp()
                  and (m.starts_at at time zone 'Asia/Shanghai')::time=(d.starts_at at time zone 'Asia/Shanghai')::time
                  and m.ends_at-m.starts_at=d.ends_at-d.starts_at and m.result->'exclusions'='[]'::jsonb
            ) o on true
            where (:day='' or d.day=nullif(:day,'')::date)
              and (:owner='' or (:owner='*' and d.owner_id is null) or p.login=:owner)
              and (:status='' or d.status=:status)
              and case when :bucket='review' then d.status='RESOLVED' and o.first_at is not null
                       else d.status in ('OPEN','CONFIRMED') and
                         (:bucket='open' or (:bucket='today' and d.day=d.today) or (:bucket='past' and d.day<d.today))
                  end
            order by d.starts_at desc,d.store_id,d.alert_id limit 21 offset :offset
            """).param("stores",store==null ? ids : List.of(store)).param("actor",actor.id())
            .param("assign",actor.canAssign()).param("allOwners",!actor.role().equals("MANAGER")).param("day",day==null ? "" : day.toString())
            .param("owner",owner.strip()).param("status",status).param("bucket",bucket.name())
            .param("offset",20L*page).query((rs,i) -> {
                var date = rs.getObject(4,LocalDate.class);
                return new Task(new Store(rs.getObject(1,UUID.class),rs.getString(2),rs.getString(3)),
                    date,date.minusWeeks(1),rs.getString(5),rs.getObject(6,LocalTime.class),rs.getObject(7,LocalTime.class),
                    new Overview.Alert(rs.getObject(8,UUID.class),rs.getInt(9),"active",rs.getString(10),
                        rs.getString(11),rs.getInt(12)),Declines.yuan(rs.getString(13)),rs.getBoolean(14),
                    rs.getObject(15,LocalDate.class),rs.getBoolean(16),rs.getBoolean(17),
                    Handling.instant(rs,18),rs.getBoolean(19),rs.getBoolean(20));
            }).list();
        return new Page(allowed,items.stream().limit(20).toList(),items.size()>20);
    }
}
