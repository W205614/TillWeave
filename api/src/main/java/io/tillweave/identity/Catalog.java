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

@RestController
@RequestMapping("/api/companies/{company}/organization/skus/{code}")
@Transactional
class Catalog {
    private final TenantAccess access;
    private final JdbcClient db;

    Catalog(TenantAccess access, JdbcClient db) {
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

    @GetMapping
    List<Revision> revisions(@PathVariable UUID company, @PathVariable String code,
                             Principal user, HttpSession session) {
        access.current(session,user,company).require("ADMIN");
        return db.sql("""
            select effective_at,name,category,on_sale from tw.sku_version join tw.sku using(tenant_id,sku_id)
            where code=? order by effective_at desc
            """).param(code).query((rs,i) -> new Revision(rs.getObject(1,OffsetDateTime.class),
                rs.getString(2),rs.getString(3),rs.getBoolean(4))).list();
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    Revision register(@PathVariable UUID company, @PathVariable String code,
                      Principal user, HttpSession session, @RequestBody Revision product) {
        var actor = access.current(session,user,company);
        actor.require("ADMIN");
        if (!code.matches("[A-Za-z0-9_-]{1,80}")) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        db.sql("insert into tw.sku(tenant_id,code) values(tw.current_tenant(),?) on conflict do nothing")
            .param(code).update();
        UUID sku = db.sql("select sku_id from tw.sku where code=?").param(code).query(UUID.class).single();
        int rows = db.sql("""
            insert into tw.sku_version(tenant_id,sku_id,effective_at,name,category,on_sale)
            values(tw.current_tenant(),?,?,?,?,?) on conflict do nothing
            """).params(sku,product.effectiveAt(),product.name(),product.category(),product.onSale()).update();
        if (rows==0) throw new ResponseStatusException(HttpStatus.CONFLICT);
        access.audit(actor.id(),"SKU_VERSION_CREATED",sku);
        return product;
    }
}
