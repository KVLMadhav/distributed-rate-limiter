package dev.learning.limiter;

import java.math.BigDecimal;
import java.util.List;

public final class TokenBucketAlgorithm implements RateLimitAlgorithm {
    public Decision evaluate(State s, int cost, long now, List<Event> events) {
        // Integer millionths retain refill precision even when checks arrive frequently.
        long refill = Math.min(WINDOW_MS, now - s.updatedAt()) * 1000;
        long available = Math.min(LIMIT * MICROS, s.balance() + refill);
        long required = cost * MICROS;
        boolean allowed = available >= required;
        long remaining = allowed ? available - required : available;
        long wait = allowed ? 0 : RateLimitAlgorithm.ceilDivide(required - available, 1000);
        return RateLimitAlgorithm.decision(allowed, BigDecimal.valueOf(remaining, 6), wait,
                new State(remaining, 0, 0, 0, now));
    }
}
