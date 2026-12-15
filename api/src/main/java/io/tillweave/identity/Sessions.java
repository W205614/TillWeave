package io.tillweave.identity;

import java.security.Principal;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class Sessions {
    private final JdbcClient db;

    Sessions(JdbcClient db) {
        this.db = db;
    }

    @GetMapping("/api/csrf")
    Map<String,String> csrf(CsrfToken token) {
        return Map.of("token", token.getToken());
    }

    @GetMapping("/api/session")
    Map<String,String> session(Principal principal) {
        var id = db.sql("select tw.active_account(?)").param(principal.getName()).query(UUID.class).single();
        return Map.of("login", principal.getName(), "accountId", id.toString());
    }
}
