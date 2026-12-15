package io.tillweave.identity;

import jakarta.servlet.http.HttpSession;
import java.security.Principal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

@RestController
@RequestMapping("/api/companies/{company}/organization/stores/{store}/calendar/{day}")
@Transactional
class StoreCalendar {
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private final TenantAccess access;
    private final JdbcClient db;
    private final JsonMapper json;

    StoreCalendar(TenantAccess access, JdbcClient db, JsonMapper json) {
        this.access = access;
        this.db = db;
        this.json = json;
    }

    record Shift(OffsetDateTime opens, OffsetDateTime closes) {}
    record Calendar(Integer revision, List<Shift> shifts) {}

    private Calendar current(UUID store, LocalDate day) {
        return db.sql("""
            select coalesce(c.revision,0),coalesce((
                select jsonb_agg(jsonb_build_object('opens',lower(span),'closes',upper(span)) order by n)
                from unnest(c.shift_hours) with ordinality hours(span,n)), '[]'::jsonb)
            from tw.store s join tw.region r using(tenant_id,region_id)
            left join tw.calendar_day c on c.tenant_id=s.tenant_id and c.store_id=s.store_id and c.business_date=?
            where s.store_id=? and s.active and r.active for share of s,r
            """).params(day,store)
            .query((rs,i) -> new Calendar(rs.getInt(1),List.of(json.readValue(rs.getString(2),Shift[].class))))
            .optional().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    @GetMapping
    Calendar get(@PathVariable UUID company, @PathVariable UUID store, @PathVariable LocalDate day,
                 Principal user, HttpSession session) {
        access.current(session,user,company).require("ADMIN");
        return current(store,day);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    Calendar update(@PathVariable UUID company, @PathVariable UUID store, @PathVariable LocalDate day,
                    Principal user, HttpSession session, @RequestParam UUID requestId, @RequestBody Calendar change) {
        var actor = access.current(session,user,company);
        actor.require("ADMIN");
        if (change.revision()==null || change.revision()<0 || change.shifts()==null) throw invalid();
        var start = day.atStartOfDay(ZONE).toOffsetDateTime();
        var end = day.plusDays(1).atStartOfDay(ZONE).toOffsetDateTime();
        OffsetDateTime previous = null;
        for (var shift : change.shifts()) {
            if (shift==null || shift.opens()==null || shift.closes()==null
                    || !shift.opens().isBefore(shift.closes())
                    || shift.opens().getNano()!=0 || shift.closes().getNano()!=0
                    || !shift.opens().isBefore(end) || !shift.closes().isAfter(start)
                    || previous!=null && shift.opens().isBefore(previous)) throw invalid();
            previous = shift.closes();
        }
        var revision = current(store,day).revision();
        String input = store+":"+day+":"+json.writeValueAsString(change);
        var receipt = access.change(actor.id(),"CALENDAR_UPDATED",requestId,input,() -> {
            if (!revision.equals(change.revision())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT);
            }
            int written = db.sql("""
                insert into tw.store_calendar(tenant_id,store_id,business_date,revision,region_id,shift_hours)
                select tenant_id,store_id,?,?,region_id,array(
                    select tstzrange(opens,closes,'[)') from jsonb_to_recordset(?::jsonb)
                    as shifts(opens timestamptz,closes timestamptz) order by opens)
                from tw.store where store_id=? on conflict do nothing
                """).params(day,change.revision()+1,json.writeValueAsString(change.shifts()),store).update();
            if (written==0) throw new ResponseStatusException(HttpStatus.CONFLICT);
            return new TenantAccess.Receipt(store,change.revision()+1);
        });
        return new Calendar(Math.toIntExact(receipt.version()),change.shifts());
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST);
    }
}
