package com.jiejie.exam.security;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LoginAttemptGuardTest {

    @Test
    void 五次失败后锁定_窗口外的旧失败不再计数() {
        TestClock clock = new TestClock(Instant.parse("2026-10-12T10:00:00Z"));
        LoginAttemptGuard guard = new LoginAttemptGuard(clock);
        for (int i = 0; i < 4; i++) guard.recordFailure("s001");
        assertFalse(guard.isBlocked("s001"));

        guard.recordFailure("s001");
        assertTrue(guard.isBlocked("s001"));

        clock.advance(Duration.ofMinutes(16));
        assertFalse(guard.isBlocked("s001"));
    }

    @Test
    void 成功登录后清零() {
        TestClock clock = new TestClock(Instant.parse("2026-10-12T10:00:00Z"));
        LoginAttemptGuard guard = new LoginAttemptGuard(clock);
        for (int i = 0; i < 5; i++) guard.recordFailure("s001");
        assertTrue(guard.isBlocked("s001"));

        guard.reset("s001");
        assertFalse(guard.isBlocked("s001"));
    }

    private static final class TestClock extends Clock {
        private Instant now;

        TestClock(Instant now) { this.now = now; }

        void advance(Duration d) { now = now.plus(d); }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }
}
