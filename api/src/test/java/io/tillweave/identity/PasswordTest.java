package io.tillweave.identity;

import java.util.UUID;
import java.time.Clock;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PasswordTest {
    @Test
    void saltedPasswords() {
        var encoder = new SessionSecurity().passwords();
        var raw = UUID.randomUUID().toString();
        var encoded = encoder.encode(raw);
        assertNotEquals(encoded, encoder.encode(raw));
        assertTrue(encoder.matches(raw, encoded));
        assertFalse(encoder.matches(raw + "x", encoded));
    }

    @Test
    void attemptsAreBoundedPerPeer() {
        var limit = new SessionSecurity.LoginLimit(Clock.fixed(
            java.time.Instant.EPOCH, java.time.ZoneOffset.UTC));
        for (int i = 0; i < 20; i++) {
            assertTrue(limit.allow("first"));
        }
        assertFalse(limit.allow("first"));
        assertTrue(limit.allow("second"));
    }
}
