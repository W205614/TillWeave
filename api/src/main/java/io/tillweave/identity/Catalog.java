package io.tillweave.identity;

import jakarta.servlet.http.HttpSession;
import java.security.Principal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

@RestController
@RequestMapping("/api/companies/{company}/organization/skus")
@Transactional
class Catalog {
    private final TenantAccess access;
    private final JdbcClient db;

    private final JsonMapper json;

    Catalog(TenantAccess access, JdbcClient db, JsonMapper json) {
        this.json = json;
        this.access = access;
        this.db = db;
    }

    record Revision(OffsetDateTime effectiveAt, String name, String category, Boolean onSale) {
        Revision {
            if (effectiveAt==null || effectiveAt.getNano()!=0 || onSale==null
                    || name==null || name.isBlank() || name.length()>100
                    || category==null || category.isBlank() || category.length()>100) {
                throw new IllegalArgumentException("Invalid product version");
            }
        }
    }

    record Item(String code, String name, String category, boolean onSale, OffsetDateTime effectiveAt) {}

    @GetMapping
    List<Item> list(@PathVariable UUID company, Principal user, HttpSession session,
                    @RequestParam(defaultValue="") String q, @RequestParam(defaultValue="0") int page) {
        access.current(session,user,company).require("ADMIN");
        if (q.length()>100 || page<0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return db.sql("""
            select s.code,v.name,v.category,v.on_sale,v.effective_at from tw.sku s
            cross join lateral (
                select name,category,on_sale,effective_at from tw.sku_version v
                where v.tenant_id=s.tenant_id and v.sku_id=s.sku_id order by effective_at desc limit 1
            ) v
            where strpos(lower(s.code),lower(:q))>0 or strpos(lower(v.name),lower(:q))>0
            order by s.code limit 21 offset :start
            """).param("q",q.strip()).param("start",20L*page)
            .query((rs,i) -> new Item(rs.getString(1),rs.getString(2),rs.getString(3),
                rs.getBoolean(4),rs.getObject(5,OffsetDateTime.class))).list();
    }

    @GetMapping("/{code}")
    List<Revision> revisions(@PathVariable UUID company, @PathVariable String code,
                             Principal user, HttpSession session) {
        access.current(session,user,company).require("ADMIN");
        return db.sql("""
            select effective_at,name,category,on_sale from tw.sku_version join tw.sku using(tenant_id,sku_id)
            where code=? order by effective_at desc
            """).param(code).query((rs,i) -> new Revision(rs.getObject(1,OffsetDateTime.class),
                rs.getString(2),rs.getString(3),rs.getBoolean(4))).list();
    }

    @PostMapping("/{code}")
    @ResponseStatus(HttpStatus.CREATED)
    Revision register(@PathVariable UUID company, @PathVariable String code,
                      Principal user, HttpSession session, @RequestParam UUID requestId, @RequestBody Revision product) {
        var actor = access.current(session,user,company);
        actor.require("ADMIN");
        if (!code.matches("[A-Za-z0-9_-]{1,80}")) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        access.change(actor.id(),"SKU_VERSION_CREATED",requestId,code+":"+json.writeValueAsString(product),() -> {
            db.sql("insert into tw.sku(tenant_id,code) values(tw.current_tenant(),?) on conflict do nothing")
                .param(code).update();
            UUID sku = db.sql("select sku_id from tw.sku where code=?").param(code).query(UUID.class).single();
            int rows = db.sql("""
                insert into tw.sku_version(tenant_id,sku_id,effective_at,name,category,on_sale)
                values(tw.current_tenant(),?,?,?,?,?) on conflict do nothing
                """).params(sku,product.effectiveAt(),product.name(),product.category(),product.onSale()).update();
            if (rows==0) throw new ResponseStatusException(HttpStatus.CONFLICT);
            return new TenantAccess.Receipt(sku,product.effectiveAt().toEpochSecond());
        });
        return product;
    }
}
