package io.tillweave.identity;

import jakarta.servlet.http.HttpSession;
import java.security.Principal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/companies/{company}/audit")
class AuditLog {
    private final TenantAccess access;
    private final JdbcClient db;

    AuditLog(TenantAccess access, JdbcClient db) {
        this.access = access;
        this.db = db;
    }

    record Event(UUID id, Instant time, UUID actor, String action, UUID target, UUID request, String result) {}

    @GetMapping
    @Transactional
    List<Event> list(@PathVariable UUID company, Principal user, HttpSession session,
                     @RequestParam(required=false) OffsetDateTime start,
                     @RequestParam(required=false) OffsetDateTime end,
                     @RequestParam(required=false) String action,
                     @RequestParam(required=false) UUID target,
                     @RequestParam(required=false) UUID trace,
                     @RequestParam(required=false) OffsetDateTime before,
                     @RequestParam(required=false) UUID cursor) {
        access.current(session,user,company).require("AUDITOR");
        if ((start!=null && end!=null && !end.isAfter(start))
            || (action!=null && !action.matches("[A-Z_]{1,64}")) || (before==null)!=(cursor==null)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        var filters = new StringBuilder();
        var params = new java.util.HashMap<String,Object>();
        if (start!=null) { filters.append(" and a.happened_at>=:start"); params.put("start",start); }
        if (end!=null) { filters.append(" and a.happened_at<:end"); params.put("end",end); }
        if (action!=null) { filters.append(" and a.action=:action"); params.put("action",action); }
        if (target!=null) { filters.append(" and a.target=:target"); params.put("target",target); }
        if (trace!=null) {
            filters.append(" and (a.event_id=:trace or a.request_id=:trace or a.target=:trace)");
            params.put("trace",trace);
        }
        if (cursor!=null) {
            filters.append(" and (a.happened_at,a.event_id)<(:before,:cursor)");
            params.put("before",before);
            params.put("cursor",cursor);
        }
        return db.sql("""
            select a.event_id,a.happened_at,a.actor_id,a.action,a.target,a.request_id,
                   case when a.action='RECOMPUTE_REQUESTED' then r.state
                        when a.action in ('UPLOAD_REQUESTED','UPLOAD_DUPLICATE') then u.state
                        when a.action='INQUIRY_OPENED' and i.inquiry_id is not null then
                            coalesce(i.result->>'status',case when i.cancelled then 'cancelled'
                                when i.started_at<now()-interval '30 seconds' then 'timeout' else 'running' end)
                        else 'committed' end
            from tw.audit a
            left join tw.inquiry_run i on a.action='INQUIRY_OPENED'
                and i.tenant_id=a.tenant_id and i.inquiry_id=a.target
            left join tw.upload u on a.action in ('UPLOAD_REQUESTED','UPLOAD_DUPLICATE')
                and u.tenant_id=a.tenant_id and u.upload_id=a.target
            left join tw.recompute r on a.action='RECOMPUTE_REQUESTED'
                and r.tenant_id=a.tenant_id and r.job_id=a.target
            where true
            """ + filters + " order by a.happened_at desc,a.event_id desc limit 21")
            .params(params).query((rs,i) -> new Event(rs.getObject(1,UUID.class),
                rs.getTimestamp(2).toInstant(),rs.getObject(3,UUID.class),rs.getString(4),
                rs.getObject(5,UUID.class),rs.getObject(6,UUID.class),rs.getString(7))).list();
    }
}
