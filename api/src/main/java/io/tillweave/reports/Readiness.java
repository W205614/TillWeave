package io.tillweave.reports;

import io.tillweave.identity.TenantAccess;
import jakarta.servlet.http.HttpSession;
import java.security.Principal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
class Readiness {
    private final TenantAccess access;
    private final JdbcClient db;

    Readiness(TenantAccess access, JdbcClient db) {
        this.access = access;
        this.db = db;
    }

    record Check(String code, String name, String region, LocalDate statisticsStart, Integer calendarRevision,
                 boolean closed, String source, Integer sourceVersion, String evidence, boolean missingParts,
                 boolean importer, boolean recomputer, boolean viewer, boolean catalog,
                 int windows, int stale, int posted, int eligible, int baseline, int baselineStale, int comparable,
                 boolean lines, boolean mapped, boolean lineGap, boolean inventory) {}

    @GetMapping("/api/companies/{company}/organization/readiness")
    @Transactional
    List<Check> inspect(@PathVariable UUID company, Principal user, HttpSession session, @RequestParam LocalDate day,
                        @RequestParam(defaultValue="") String q, @RequestParam(defaultValue="0") int page) {
        access.current(session,user,company).require("ADMIN");
        if (day.getYear()<2 || day.getYear()>9999 || q.length()>100 || page<0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        // Keep all detail and monetary values in the database. Compare only the same source and exact window.
        return db.sql("""
            with current_page as (
                select s.tenant_id,s.store_id,s.code,s.name,s.region_id,s.statistics_start
                from tw.store s join tw.region r using(tenant_id,region_id)
                where s.active and r.active and (strpos(lower(s.code),lower(:q))>0 or strpos(lower(s.name),lower(:q))>0)
                order by s.code limit 21 offset :offset
            ), shops as materialized (
                select s.*,p.source,p.version,p.inventory
                from current_page s left join lateral (
                    select source,version,inventory from tw.primary_source p
                    where p.tenant_id=s.tenant_id and p.store_id=s.store_id and effective_date<=:day
                    order by effective_date desc limit 1
                ) p on true
            ), pending as (
                select distinct s.store_id from shops s join tw.pending_deliveries x using(tenant_id,store_id)
                where (s.source is null or x.source=s.source) and x.starts_at::timestamptz>=:start
                  and x.starts_at::timestamptz<:finish
            ), grants as (
                select s.store_id,g.account_id from shops s join tw.store_grant g using(tenant_id,store_id)
                union all
                select s.store_id,g.account_id from shops s join tw.region_grant g using(tenant_id,region_id)
            ), staffing as (
                select g.store_id,bool_or(m.role='DATA' and m.can_import) importer,
                       bool_or(m.role='DATA' and m.can_recompute) recomputer,
                       bool_or(m.role in ('HQ','REGION','ANALYST','MANAGER')) viewer
                from grants g join tw.member m using(account_id) join tw.member_logins() a using(account_id)
                where m.active and a.account_id=tw.active_account(a.login)
                group by g.store_id
            ), periods as materialized (
                select m.tenant_id,m.store_id,m.version_id,m.source,m.starts_at,m.ends_at,m.stale,
                       m.result->'exclusions'='[]'::jsonb eligible,
                       m.result#>>'{sources,payment,posted}'='true' and m.result#>>'{sources,refund,posted}'='true' posted,
                       m.result#>>'{sources,line,posted}'='true' and m.result->'pending'='[]'::jsonb lines,
                       m.result#>>'{sources,inventory,posted}'='true' inventory
                from shops s join tw.latest_metric m using(tenant_id,store_id)
                where m.definition=:definition and (s.source is null or s.source=m.source) and (
                    (m.starts_at>=:start and m.starts_at<:finish)
                    or (m.starts_at>=:previous and m.starts_at<:previousEnd))
            ), coverage as (
                select c.store_id,count(*) windows,count(*) filter(where c.stale) stale,
                       count(*) filter(where not c.stale and c.posted) posted,
                       count(*) filter(where not c.stale and c.eligible) eligible,
                       count(b.version_id) baseline,count(*) filter(where b.stale) baseline_stale,
                       count(*) filter(where not c.stale and c.eligible and not b.stale and b.eligible) comparable,
                       bool_or(c.lines is not true) line_gap,bool_and(c.inventory is true) inventory
                from periods c left join periods b on b.store_id=c.store_id and b.source=c.source
                    and b.starts_at=((c.starts_at at time zone 'Asia/Shanghai')-interval '7 days') at time zone 'Asia/Shanghai'
                    and b.ends_at=((c.ends_at at time zone 'Asia/Shanghai')-interval '7 days') at time zone 'Asia/Shanghai'
                where c.starts_at>=:start group by c.store_id
            ), mapping as (
                select p.store_id,bool_and(e.name is not null and e.category is not null) mapped
                from periods p join tw.version_event e using(tenant_id,store_id,version_id)
                where p.starts_at>=:start and not p.stale and e.kind='line' group by p.store_id
            )
            select s.code,s.name,r.code || ' · ' || r.name region,s.statistics_start,d.revision calendar_revision,
                   isempty(d.open_hours) is true closed,s.source,s.version source_version,s.inventory evidence,
                   pending.store_id is not null missing_parts,
                   f.importer is true importer,f.recomputer is true recomputer,f.viewer is true viewer,
                   exists(select from tw.sku_version where effective_at<:finish) catalog,
                   coalesce(c.windows,0) windows,coalesce(c.stale,0) stale,coalesce(c.posted,0) posted,
                   coalesce(c.eligible,0) eligible,coalesce(c.baseline,0) baseline,
                   coalesce(c.baseline_stale,0) baseline_stale,coalesce(c.comparable,0) comparable,
                   m.mapped is not null lines,m.mapped is true mapped,
                   c.line_gap is true line_gap,c.inventory is true inventory
            from shops s left join tw.calendar_day d on d.tenant_id=s.tenant_id and d.store_id=s.store_id and d.business_date=:day
            join tw.region r on r.tenant_id=s.tenant_id and r.region_id=coalesce(d.region_id,s.region_id)
            left join pending on pending.store_id=s.store_id
            left join staffing f on f.store_id=s.store_id
            left join coverage c on c.store_id=s.store_id
            left join mapping m on m.store_id=s.store_id
            order by s.code
            """).param("q",q.strip()).param("offset",20L*page).param("day",day).param("definition",Overview.DEFINITION)
            .param("start",day.atStartOfDay(Overview.ZONE).toOffsetDateTime())
            .param("finish",day.plusDays(1).atStartOfDay(Overview.ZONE).toOffsetDateTime())
            .param("previous",day.minusDays(7).atStartOfDay(Overview.ZONE).toOffsetDateTime())
            .param("previousEnd",day.minusDays(6).atStartOfDay(Overview.ZONE).toOffsetDateTime())
            .query(Check.class).list();
    }
}
