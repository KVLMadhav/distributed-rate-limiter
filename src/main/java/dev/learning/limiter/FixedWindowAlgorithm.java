package dev.learning.limiter;

import java.math.BigDecimal;
import java.util.List;

public final class FixedWindowAlgorithm implements RateLimitAlgorithm {
    public Decision evaluate(State s, int cost, long now, List<Event> events) {
        long start = now - now % WINDOW_MS;
        long used = s.windowStart() == start ? s.current() : 0;
        boolean allowed = used + cost <= LIMIT;
        long next = allowed ? used + cost : used;
        return RateLimitAlgorithm.decision(allowed, BigDecimal.valueOf(LIMIT - next), start + WINDOW_MS - now,
                new State(0, next, 0, start, now));
    }
}
