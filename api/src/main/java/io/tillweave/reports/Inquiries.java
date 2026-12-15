package io.tillweave.reports;

import io.tillweave.identity.TenantAccess;
import io.tillweave.reports.InquiryFrames.Scope;
import jakarta.servlet.http.HttpSession;
import java.security.Principal;
import java.time.Instant;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@RestController
@RequestMapping("/api/companies/{company}/inquiries")
class Inquiries {
    private final JdbcClient db;
    private final TenantAccess access;
    private final InquiryFrames frames;
    private final Investigation investigation;
    private final JsonMapper json;

    Inquiries(JdbcClient db, TenantAccess access, InquiryFrames frames, Investigation investigation, JsonMapper json) {
        this.db = db;
        this.access = access;
        this.frames = frames;
        this.investigation = investigation;
        this.json = json;
    }

    record Start(UUID trace, UUID store, UUID previous, JsonNode selection) {
        InquiryFrames.Selection target() {
            if (selection==null || selection.isNull()) return null;
            if (store==null || !selection.path("sku").isString()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
            }
            return new InquiryFrames.Selection(selection.get("sku").asString(),
                offset(selection.get("from")),offset(selection.get("until")));
        }

        // Binding as Integer would silently truncate fractional seconds.
        private Integer offset(JsonNode n) {
            if (n==null || n.isNull()) return null;
            if (!n.isInt()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
            return n.intValue();
        }
    }
    record Inquiry(UUID id, Instant opened, Scope scope, String state) {}
    private record Saved(UUID id, Instant opened, Scope scope) {}

    private TenantAccess.Member member(UUID company, Principal user, HttpSession session) {
        var actor = access.current(session,user,company);
        actor.require("HQ","REGION","MANAGER","ANALYST");
        return actor;
    }

    private Saved saved(UUID id, UUID actor) {
        return db.sql("select opened_at,scope from tw.inquiry where inquiry_id=? and actor_id=?")
            .params(id,actor).query((rs,i) -> new Saved(id,rs.getTimestamp(1).toInstant(),
                json.readValue(rs.getString(2),Scope.class)))
            .optional().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    private String state(TenantAccess.Member actor, Scope scope) {
        var stores = access.stores(actor).stream().collect(Collectors.toMap(TenantAccess.Store::id,
            TenantAccess.Store::code));
        for (var row : scope.locations()) {
            if (!row.code().equals(stores.get(row.store()))) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        if (scope.definition()!=Overview.DEFINITION) return "expired";
        // Include previously missing windows so an initial gap also expires on publication.
        boolean expired = db.sql("""
            with expected as (
                select (item->>'store')::uuid store_id, period.starts_at,period.ends_at,
                       (period.data->>'version')::uuid version_id,
                       (item->'action'->>'id')::uuid alert_id,
                       coalesce((item->'action'->>'version')::int,0) manual
                from jsonb_array_elements(?::jsonb) item
                cross join lateral (values (?::timestamptz,?::timestamptz,item->'current'),
                                           (?::timestamptz,?::timestamptz,item->'baseline'))
                    period(starts_at,ends_at,data)
            )
            select exists(
                select from expected e left join tw.latest_metric m
                  on m.store_id=e.store_id and m.starts_at=e.starts_at and m.ends_at=e.ends_at
                    and m.definition=? and m.source=?
                where m.stale or m.version_id is distinct from e.version_id
                   or e.manual<>coalesce((select max(version) from tw.handling h where h.alert_id=e.alert_id),0)
            )
            """).params(json.writeValueAsString(scope.locations()),
                scope.day().atTime(scope.start()).atZone(Overview.ZONE).toOffsetDateTime(),
                Overview.windowEnd(scope.day(),scope.end()),
                scope.day().minusWeeks(1).atTime(scope.start()).atZone(Overview.ZONE).toOffsetDateTime(),
                Overview.windowEnd(scope.day().minusWeeks(1),scope.end()),
                scope.definition(),scope.source()).query(Boolean.class).single();
        if (expired) return "expired";
        return scope.ready() ? "ready" : "gap";
    }

    @PostMapping
    @Transactional
    @ResponseStatus(HttpStatus.CREATED)
    Inquiry open(@PathVariable UUID company, Principal user, HttpSession session, @RequestBody Start start) {
        var actor = member(company,user,session);
        if (start.trace()==null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var scope = frames.select(company,actor.id(),start.trace(),start.store(),start.target());
        if (start.previous()!=null && !saved(start.previous(),actor.id()).scope().equals(scope)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
        var state = state(actor,scope);
        if (state.equals("expired")) throw new ResponseStatusException(HttpStatus.CONFLICT);
        if (scope.selection()!=null) {
            if (!scope.ready()) throw new ResponseStatusException(HttpStatus.CONFLICT);
            investigation.validate(company,scope.locations().getFirst(),scope.selection(),user,session);
        }
        var inquiry = db.sql("""
            insert into tw.inquiry(tenant_id,actor_id,previous_id,scope)
            values(tw.current_tenant(),?,?,?::jsonb) returning inquiry_id,opened_at
            """).params(actor.id(),start.previous(),json.writeValueAsString(scope))
            .query((rs,i) -> new Inquiry(rs.getObject(1,UUID.class),rs.getTimestamp(2).toInstant(),scope,state)).single();
        access.audit(actor.id(),"INQUIRY_OPENED",inquiry.id());
        return inquiry;
    }

    @GetMapping("/{id}")
    @Transactional
    Inquiry read(@PathVariable UUID company, @PathVariable UUID id, Principal user, HttpSession session) {
        var actor = member(company,user,session);
        var inquiry = saved(id,actor.id());
        return new Inquiry(id,inquiry.opened(),inquiry.scope(),state(actor,inquiry.scope()));
    }
}
