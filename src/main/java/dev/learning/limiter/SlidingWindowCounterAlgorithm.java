package dev.learning.limiter;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;

public final class SlidingWindowCounterAlgorithm implements RateLimitAlgorithm {
    public Decision evaluate(State s, int cost, long now, List<Event> events) {
        long start = now - now % WINDOW_MS;
        long current = s.windowStart() == start ? s.current() : 0;
        long previous = s.windowStart() == start ? s.previous()
                : s.windowStart() == start - WINDOW_MS ? s.current() : 0;
        long offset = now - start;
        // Approximation: current + previous * unexpired fraction. Compare integer numerators.
        long estimated = current * WINDOW_MS + previous * (WINDOW_MS - offset);
        boolean allowed = estimated + cost * WINDOW_MS <= LIMIT * WINDOW_MS;
        long wait = 0;
        if (!allowed) {
            if (current + cost <= LIMIT && previous > 0) {
                wait = RateLimitAlgorithm.ceilDivide(estimated - (LIMIT - cost) * WINDOW_MS, previous);
            } else {
                wait = WINDOW_MS - offset
                        + RateLimitAlgorithm.ceilDivide((current - (LIMIT - cost)) * WINDOW_MS, current);
            }
        }
        long next = current + (allowed ? cost : 0);
        BigDecimal remaining = BigDecimal.valueOf(LIMIT * WINDOW_MS - estimated - (allowed ? cost * WINDOW_MS : 0))
                .divide(BigDecimal.valueOf(WINDOW_MS), 6, RoundingMode.DOWN);
        return RateLimitAlgorithm.decision(allowed, remaining, wait, new State(0, next, previous, start, now));
    }
}
