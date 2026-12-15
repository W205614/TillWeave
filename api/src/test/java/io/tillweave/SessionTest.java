package io.tillweave;

import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SessionTest {
    @LocalServerPort int port;
    @Autowired BCryptPasswordEncoder encoder;
    final CookieManager cookies = new CookieManager();
    final HttpClient client = HttpClient.newBuilder().cookieHandler(cookies).build();
    final String password = UUID.randomUUID().toString();

    HttpResponse<String> send(String path, String body, String token) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/" + path))
            .timeout(Duration.ofSeconds(10));
        if (body != null) {
            builder.header("Content-Type", "application/x-www-form-urlencoded")
                   .POST(HttpRequest.BodyPublishers.ofString(body));
        }
        if (token != null) {
            builder.header("X-CSRF-TOKEN", token);
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    String csrf() throws Exception {
        var result = send("csrf", null, null);
        assertEquals(200, result.statusCode());
        return new JsonMapper().readTree(result.body()).get("token").asString();
    }

    String cookie() {
        return cookies.getCookieStore().getCookies().getFirst().getValue();
    }

    @Test
    void sessionLifecycle() throws Exception {
        assertEquals("isolated", System.getenv("TW_TEST_CLUSTER"));
        try (var admin = DriverManager.getConnection(System.getenv("TW_JDBC_URL"), "tw_migrate", "");
             var add = admin.prepareStatement("insert into tw.account(login,password_hash) values ('tester',?)")) {
            add.setString(1, encoder.encode(password));
            add.executeUpdate();
            var form = "username=tester&password=" + password;
            assertEquals(401, send("session", null, null).statusCode());
            assertEquals(403, send("login", form, null).statusCode());
            var token = csrf();
            var original = cookie();
            assertEquals(401, send("login", form + "x", token).statusCode());
            assertEquals(204, send("login", form, token).statusCode());
            assertFalse(original.equals(cookie()));
            var session = send("session", null, null);
            assertEquals(200, session.statusCode());
            assertEquals("{\"login\":\"tester\"}", session.body());
            assertEquals(403, send("logout", "", token).statusCode());
            assertEquals(204, send("logout", "", csrf()).statusCode());
            assertEquals(401, send("session", null, null).statusCode());
            assertEquals(204, send("login", form, csrf()).statusCode());
            try (var disable = admin.createStatement()) {
                disable.executeUpdate("update tw.account set active=false where login='tester'");
            }
            assertEquals(401, send("session", null, null).statusCode());
            assertEquals(401, send("login", form, csrf()).statusCode());
        }
    }
}
