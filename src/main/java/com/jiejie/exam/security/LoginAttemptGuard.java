package com.jiejie.exam.security;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;

@Component
public class LoginAttemptGuard {

    static final int MAX_FAILURES = 5;
    static final Duration WINDOW = Duration.ofMinutes(15);

    private final Cache<String, Deque<Instant>> failures = Caffeine.newBuilder()
            .expireAfterAccess(WINDOW)
            .maximumSize(100_000)
            .build();
    private final Clock clock;

    public LoginAttemptGuard(Clock clock) {
        this.clock = clock;
    }

    public boolean isBlocked(String username) {
        Deque<Instant> times = failures.getIfPresent(username);
        if (times == null) {
            return false;
        }
        synchronized (times) {
            evict(times, Instant.now(clock).minus(WINDOW));
            return times.size() >= MAX_FAILURES;
        }
    }

    public void recordFailure(String username) {
        Deque<Instant> times = failures.get(username, k -> new ArrayDeque<>());
        synchronized (times) {
            Instant now = Instant.now(clock);
            evict(times, now.minus(WINDOW));
            times.addLast(now);
        }
    }

    public void reset(String username) {
        failures.invalidate(username);
    }

    private static void evict(Deque<Instant> times, Instant cutoff) {
        while (!times.isEmpty() && !times.peekFirst().isAfter(cutoff)) {
            times.pollFirst();
        }
    }
}
