package io.tillweave.identity;

import java.io.IOException;
import java.time.Clock;
import java.util.HashMap;
import java.util.Map;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.context.SecurityContextHolderFilter;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

@Configuration
class SessionSecurity {
    @Bean
    BCryptPasswordEncoder passwords() {
        return new BCryptPasswordEncoder(12);
    }

    @Bean
    UserDetailsService accounts(JdbcClient db) {
        return login -> db.sql("select * from tw.login_account(?)").param(login)
            .query((rs, n) -> User.withUsername(login).password(rs.getString(1))
                .disabled(!rs.getBoolean(2)).authorities("ACCOUNT").build())
            .optional().orElseThrow(() -> new UsernameNotFoundException("Unknown account"));
    }

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, JdbcClient db) throws Exception {
        return http.authorizeHttpRequests(auth -> auth
                .requestMatchers("/api/csrf", "/api/login").permitAll()
                .anyRequest().authenticated())
            .requestCache(cache -> cache.disable())
            .exceptionHandling(errors -> errors
                .authenticationEntryPoint((req, res, error) -> res.setStatus(401))
                .accessDeniedHandler((req, res, error) -> res.setStatus(403)))
            .formLogin(form -> form.loginPage("/api/login").loginProcessingUrl("/api/login")
                .successHandler((req, res, auth) -> {
                    req.getSession().removeAttribute("company");
                    res.setStatus(204);
                })
                .failureHandler((req, res, error) -> res.setStatus(401)))
            .logout(logout -> logout.logoutUrl("/api/logout")
                .logoutSuccessHandler((req, res, auth) -> res.setStatus(204)))
            .addFilterBefore(new LoginLimit(Clock.systemUTC()), UsernamePasswordAuthenticationFilter.class)
            .addFilterAfter(new AccountStatus(db), SecurityContextHolderFilter.class)
            .build();
    }

    private static final class AccountStatus extends OncePerRequestFilter {
        private final JdbcClient db;

        AccountStatus(JdbcClient db) {
            this.db = db;
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                        FilterChain chain) throws ServletException, IOException {
            var auth = SecurityContextHolder.getContext().getAuthentication();
            if (auth != null && !db.sql("select tw.active_account(?) is not null")
                    .param(auth.getName()).query(Boolean.class).single()) {
                SecurityContextHolder.clearContext();
                var session = request.getSession(false);
                if (session != null) {
                    session.invalidate();
                }
                response.setStatus(401);
                return;
            }
            chain.doFilter(request, response);
        }
    }

    static final class LoginLimit extends OncePerRequestFilter {
        private final Clock clock;
        private final Map<String,Integer> attempts = new HashMap<>();
        private long minute = -1;

        LoginLimit(Clock clock) {
            this.clock = clock;
        }

        synchronized boolean allow(String address) {
            long now = clock.millis() / 60000;
            if (now != minute) {
                minute = now;
                attempts.clear();
            }
            if (attempts.size() >= 4096 && !attempts.containsKey(address)) {
                return false;
            }
            return attempts.merge(address, 1, Integer::sum) <= 20;
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                        FilterChain chain) throws ServletException, IOException {
            if ("POST".equals(request.getMethod()) && "/api/login".equals(request.getServletPath())
                    && !allow(request.getRemoteAddr())) {
                response.setStatus(429);
                return;
            }
            chain.doFilter(request, response);
        }
    }
}
