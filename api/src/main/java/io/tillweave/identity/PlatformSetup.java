package io.tillweave.identity;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.DriverManager;
import java.util.Arrays;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

public final class PlatformSetup {
    private PlatformSetup() {}

    public static void initialize() throws Exception {
        var console = System.console();
        if (console == null) {
            throw new IllegalStateException("Interactive terminal required");
        }
        String login = console.readLine("Platform login: ");
        char[] password = console.readPassword("New password: ");
        char[] database = console.readPassword("Migration role password: ");
        try (var conn = DriverManager.getConnection(System.getenv("TW_JDBC_URL"), "tw_migrate",
                                                    new String(database))) {
            createInitial(conn, login, new String(password));
        } finally {
            Arrays.fill(password, '\0');
            Arrays.fill(database, '\0');
        }
    }

    public static void createInitial(Connection conn, String login, String password) throws SQLException {
        String hash = encode(login, password, new BCryptPasswordEncoder(12));
        conn.setAutoCommit(false);
        try (var lock = conn.createStatement()) {
            lock.execute("select pg_advisory_xact_lock(584302)");
        }
        try (var insert = conn.prepareStatement("""
            insert into tw.account(login,password_hash,platform_admin)
            select ?,?,true where not exists(select from tw.account where platform_admin)
            """)) {
            insert.setString(1, login);
            insert.setString(2, hash);
            if (insert.executeUpdate() != 1) {
                conn.rollback();
                throw new IllegalStateException("Platform account already initialized");
            }
        }
        conn.commit();
    }

    static String encode(String login, String password, BCryptPasswordEncoder encoder) {
        if (login == null || !login.matches("[a-z0-9_.-]{3,64}") ||
                password == null || password.isBlank() || password.length() < 12 ||
                password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new IllegalArgumentException("Invalid account details");
        }
        return encoder.encode(password);
    }
}
