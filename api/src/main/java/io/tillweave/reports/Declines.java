package io.tillweave.reports;

import io.tillweave.identity.TenantAccess;
import jakarta.servlet.http.HttpSession;
import java.math.BigInteger;
import java.security.Principal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/companies/{company}/declines/{alert}")
class Declines {
    private final TenantAccess access;
    private final JdbcClient db;

    Declines(TenantAccess access, JdbcClient db) {
        this.access = access;
        this.db = db;
    }

    record Evidence(int revision, String conclusion, Instant recorded, LocalDate effectiveOn,
                    int dropBps, int minOrders, UUID current, UUID baseline,
                    String net, String priorNet, Long priorOrders, int definition,
                    int latestRevision, String latestConclusion) {}

    private static String yuan(String fen) {
        return fen == null ? null : Overview.yuan(new BigInteger(fen));
    }

    @GetMapping("/evidence")
    @Transactional
    List<Evidence> history(@PathVariable UUID company, @PathVariable UUID alert,
                           HttpSession session, Principal user,
                           @RequestParam(required=false) Integer before) {
        var actor = access.current(session,user,company);
        actor.require("MANAGER","HQ","REGION","ANALYST");
        if (before!=null && before<=1) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var stores = access.stores(actor).stream().map(TenantAccess.Store::id).toList();
        if (stores.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        var history = db.sql("""
            select e.revision,e.conclusion,e.recorded_at,e.effective_on,r.drop_bps,r.min_orders,
                   e.current_id,e.baseline_id,c.result->>'net_fen',b.result->>'net_fen',
                   (b.result->>'orders')::bigint,c.definition,d.revision,d.conclusion
            from tw.latest_decline d join tw.decline_evidence e using(tenant_id,alert_id)
            join tw.decline_rule r on r.tenant_id=e.tenant_id and r.effective_on=e.effective_on
            join tw.metric_version c on c.tenant_id=e.tenant_id and c.version_id=e.current_id
            join tw.metric_version b on b.tenant_id=e.tenant_id and b.version_id=e.baseline_id
            where d.alert_id=:alert and d.store_id in (:stores) and e.revision<=:max
            order by e.revision desc limit 20
            """).param("alert",alert).param("stores",stores)
            .param("max",before==null ? Integer.MAX_VALUE : before-1)
            .query((rs,i) -> new Evidence(rs.getInt(1),rs.getString(2),rs.getTimestamp(3).toInstant(),
                rs.getObject(4,LocalDate.class),rs.getInt(5),rs.getInt(6),
                rs.getObject(7,UUID.class),rs.getObject(8,UUID.class),
                yuan(rs.getString(9)),yuan(rs.getString(10)),rs.getObject(11,Long.class),
                rs.getInt(12),rs.getInt(13),rs.getString(14))).list();
        if (history.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return history;
    }
}
