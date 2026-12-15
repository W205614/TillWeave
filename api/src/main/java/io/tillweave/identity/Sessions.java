package io.tillweave.identity;

import java.security.Principal;
import java.util.Map;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class Sessions {
    @GetMapping("/api/csrf")
    Map<String,String> csrf(CsrfToken token) {
        return Map.of("token", token.getToken());
    }

    @GetMapping("/api/session")
    Map<String,String> session(Principal principal) {
        return Map.of("login", principal.getName());
    }
}
