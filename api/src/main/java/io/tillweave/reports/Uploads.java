package io.tillweave.reports;

import io.tillweave.identity.TenantAccess;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.Principal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@RestController
@RequestMapping("/api/companies/{company}/uploads")
class Uploads {
    private static final Pattern PART = Pattern.compile("(payment|line|refund|inventory)-[1-9][0-9]?\\.csv");
    private static final int MAX_BYTES = 16 * 1024 * 1024;
    private final JdbcClient db;
    private final TenantAccess access;
    private final JsonMapper json;

    private final int queueLimit;

    Uploads(JdbcClient db, TenantAccess access, JsonMapper json, @Value("${tw.upload.queue-limit:20}") int queueLimit) {
        this.queueLimit = queueLimit;
        this.db = db;
        this.access = access;
        this.json = json;
    }

    record Ticket(UUID id, boolean duplicate) {}
    record Job(UUID id, String store, String state, Instant created, JsonNode result) {}
    record History(List<Job> jobs, boolean more) {}
    record Part(byte[] content, String digest) {}

    private TenantAccess.Member authorize(UUID company, Principal user, HttpSession session) {
        var actor = access.current(session,user,company);
        if (!actor.canImport()) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return actor;
    }

    @PostMapping(value="/{store}",consumes=MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.ACCEPTED)
    @Transactional
    Ticket submit(@PathVariable UUID company, @PathVariable UUID store, Principal user, HttpSession session,
                  @RequestParam("files") List<MultipartFile> files) throws IOException, NoSuchAlgorithmException {
        var actor = authorize(company,user,session);
        if (access.stores(actor).stream().noneMatch(s -> s.id().equals(store))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        var checksum = MessageDigest.getInstance("SHA-256");
        var parts = new TreeMap<String,Part>();
        long bytes = 0;
        for (var file : files) {
            var name = file.getOriginalFilename();
            if (name==null || parts.containsKey(name) || files.size()>9) throw invalid();
            if (name.equals("manifest.json")) {
                if (file.getSize()>65536) throw invalid();
            } else {
                bytes += file.getSize();
                if (!PART.matcher(name).matches() || bytes>MAX_BYTES) throw invalid();
            }
            var content = file.getBytes();
            parts.put(name,new Part(content,HexFormat.of().formatHex(checksum.digest(content))));
        }
        if (!parts.containsKey("manifest.json")) throw invalid();
        parts.forEach((name,part) -> checksum.update(
            (name+":"+part.digest()+"\n").getBytes(StandardCharsets.US_ASCII)));
        var digest = HexFormat.of().formatHex(checksum.digest());
        db.sql("select pg_advisory_xact_lock(hashtextextended(tw.current_tenant()::text,2))")
            .query((rs,i) -> true).single();
        var created = db.sql("""
            insert into tw.upload(tenant_id,store_id,requested_by,digest)
            values(tw.current_tenant(),?,?,?) on conflict do nothing returning upload_id
            """).params(store,actor.id(),digest).query(UUID.class).optional();
        if (created.isEmpty()) {
            var existing = db.sql("""
                select upload_id from tw.upload where store_id=? and digest=?
                  and state in ('queued','running','waiting','succeeded')
                """).params(store,digest).query(UUID.class).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT));
            access.audit(actor.id(),"UPLOAD_DUPLICATE",existing);
            return new Ticket(existing,true);
        }
        int queued = db.sql("select count(*) from tw.upload where state in ('queued','running')")
            .query(Integer.class).single();
        if (queued>queueLimit) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
        UUID job = created.get();
        parts.forEach((name,part) -> db.sql("""
            insert into tw.upload_file(tenant_id,upload_id,filename,digest,content)
            values(tw.current_tenant(),?,?,?,?)
            """).params(job,name,part.digest(),part.content()).update());
        access.audit(actor.id(),"UPLOAD_REQUESTED",job);
        return new Ticket(job,false);
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST);
    }

    record Gap(UUID delivery, UUID store, String source, String batch, int revision, String start,
               String end, Instant deadline, boolean overdue, JsonNode missing, UUID job) {}
    record Pending(List<TenantAccess.Store> authorized, List<Gap> tasks, boolean more) {}

    @GetMapping("/pending")
    @Transactional
    Pending pending(@PathVariable UUID company, Principal user, HttpSession session,
                    @RequestParam(required=false) UUID store, @RequestParam(required=false) LocalDate day,
                    @RequestParam(defaultValue="") String source, @RequestParam(defaultValue="") String batch,
                    @RequestParam(defaultValue="") String status, @RequestParam(defaultValue="0") int page) {
        var actor = authorize(company,user,session);
        if (page<0 || !source.matches("[A-Za-z0-9_-]{0,80}") || !batch.matches("[A-Za-z0-9_-]{0,80}")
                || !List.of("","open","overdue").contains(status)
                || day!=null && (day.getYear()<1 || day.getYear()>9999)) throw invalid();
        var allowed = access.stores(actor);
        var ids = allowed.stream().map(TenantAccess.Store::id)
            .filter(id -> store==null || store.equals(id)).toList();
        if (ids.isEmpty()) {
            if (store!=null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
            return new Pending(allowed,List.of(),false);
        }
        var tasks = db.sql("""
            select d.delivery_id,d.store_id,d.source,d.batch,d.revision,d.starts_at,d.ends_at,
                   d.deadline,d.deadline<statement_timestamp(),d.missing,
                   (select u.upload_id from tw.upload u where u.tenant_id=d.tenant_id and u.store_id=d.store_id
                     and u.state='waiting' and u.result->>'delivery'=d.delivery_id::text
                     order by u.created_at desc,u.upload_id desc limit 1)
            from tw.pending_deliveries d
            where d.store_id in (:ids) and (:day='' or left(d.starts_at,10)=:day)
              and (:source='' or d.source=:source) and (:batch='' or d.batch=:batch)
              and (:status='' or (:status='overdue')=(d.deadline<statement_timestamp()))
            order by d.deadline,d.delivery_id limit 21 offset :skip
            """).param("ids",ids).param("day",day==null ? "" : day.toString())
            .param("source",source).param("batch",batch).param("status",status).param("skip",20L*page)
            .query((rs,i) -> new Gap(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getString(3),
                rs.getString(4),rs.getInt(5),rs.getString(6),rs.getString(7),rs.getTimestamp(8).toInstant(),
                rs.getBoolean(9),json.readTree(rs.getString(10)),rs.getObject(11,UUID.class))).list();
        return new Pending(allowed,tasks.stream().limit(20).toList(),tasks.size()>20);
    }

    record Snapshot(UUID id, Instant created, String state, JsonNode result) {}
    record Receipts(Instant checked, Snapshot original, Snapshot latest) {}

    @GetMapping("/{job}/receipts")
    @Transactional
    Receipts receipts(@PathVariable UUID company, @PathVariable UUID job, @RequestParam UUID store,
                      Principal user, HttpSession session) {
        var actor = authorize(company,user,session);
        if (access.stores(actor).stream().noneMatch(s -> s.id().equals(store))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        // A delivery identifies one immutable manifest revision, including its source and store.
        return db.sql("""
            select statement_timestamp(),u.upload_id,u.created_at,u.state,u.result,
                   latest.upload_id,latest.created_at,latest.state,latest.result
            from tw.upload u join lateral (
                select upload_id,created_at,state,result from tw.upload v
                where v.tenant_id=u.tenant_id and v.store_id=u.store_id
                  and v.created_at>=u.created_at and v.result->>'delivery'=u.result->>'delivery'
                order by v.created_at desc,v.upload_id desc limit 1
            ) latest on true
            where u.store_id=? and u.upload_id=?
            """).params(store,job).query((rs,i) -> new Receipts(rs.getTimestamp(1).toInstant(),
                new Snapshot(rs.getObject(2,UUID.class),rs.getTimestamp(3).toInstant(),rs.getString(4),
                    json.readTree(rs.getString(5))),
                new Snapshot(rs.getObject(6,UUID.class),rs.getTimestamp(7).toInstant(),rs.getString(8),
                    json.readTree(rs.getString(9)))))
            .optional().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    @GetMapping
    @Transactional
    History history(@PathVariable UUID company, Principal user, HttpSession session,
                    @RequestParam UUID store, @RequestParam(defaultValue="0") int page) {
        var actor = authorize(company,user,session);
        if (page<0) throw invalid();
        if (access.stores(actor).stream().noneMatch(s -> s.id().equals(store))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        var jobs = db.sql("""
            select u.upload_id,s.name,u.state,u.created_at,u.result-'datasets'
            from tw.upload u join tw.store s using(tenant_id,store_id)
            where u.store_id=? order by u.created_at desc,u.upload_id desc limit 21 offset ?
            """).params(store,20L*page).query((rs,i) ->
                new Job(rs.getObject(1,UUID.class),rs.getString(2),rs.getString(3),rs.getTimestamp(4).toInstant(),
                    rs.getString(5)==null ? null : json.readTree(rs.getString(5)))).list();
        return new History(jobs.stream().limit(20).toList(),jobs.size()>20);
    }
}
