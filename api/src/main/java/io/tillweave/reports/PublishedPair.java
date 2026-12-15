package io.tillweave.reports;

import io.tillweave.identity.TenantAccess;
import jakarta.servlet.http.HttpSession;
import java.security.Principal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Component
class PublishedPair {
    record Window(UUID id, Instant start, Instant end, String source, boolean stale, long generation, JsonNode result) {
        int duration() {
            return Math.toIntExact(Duration.between(start,end).toSeconds());
        }
    }

    record Pair(Window current, Window baseline) {}

    private final JdbcClient db;
    private final TenantAccess access;
    private final JsonMapper json;

    PublishedPair(JdbcClient db, TenantAccess access, JsonMapper json) {
        this.db = db;
        this.access = access;
        this.json = json;
    }

    Pair read(UUID company, UUID store, UUID current, UUID baseline, Principal user, HttpSession session) {
        var actor = access.current(session,user,company);
        actor.require("HQ","REGION","MANAGER","ANALYST");
        if (access.stores(actor).stream().noneMatch(s -> s.id().equals(store))) throw missing();
        var windows = db.sql("""
            select m.version_id,m.starts_at,m.ends_at,m.source,m.generation<>c.generation,m.generation,m.result
            from tw.metric_version m join tw.input_clock c using(tenant_id,store_id)
            where m.version_id in (:ids) and m.store_id=:store and m.definition=:definition
            order by m.starts_at desc
            """).param("ids",List.of(current,baseline)).param("store",store).param("definition",Overview.DEFINITION)
            .query((rs,i) -> new Window(rs.getObject(1,UUID.class),rs.getTimestamp(2).toInstant(),
                rs.getTimestamp(3).toInstant(),rs.getString(4),rs.getBoolean(5),rs.getLong(6),json.readTree(rs.getString(7)))).list();
        if (windows.size()!=2) throw missing();
        var a = windows.getFirst();
        var b = windows.getLast();
        if (a.generation()!=b.generation() || !a.id().equals(current) || !a.source().equals(b.source())
                || !a.start().atZone(Overview.ZONE).minusWeeks(1).toInstant().equals(b.start())
                || !a.end().atZone(Overview.ZONE).minusWeeks(1).toInstant().equals(b.end())) throw missing();
        if (!a.result().get("exclusions").isEmpty() || !b.result().get("exclusions").isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
        return new Pair(a,b);
    }

    private static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND);
    }
}
