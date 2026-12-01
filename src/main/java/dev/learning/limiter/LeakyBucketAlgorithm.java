package dev.learning.limiter;

import java.math.BigDecimal;
import java.util.List;

public final class LeakyBucketAlgorithm implements RateLimitAlgorithm {
    public Decision evaluate(State s, int cost, long now, List<Event> events) {
        long drained = Math.min(WINDOW_MS, now - s.updatedAt()) * 1000;
        long occupied = Math.max(0, s.balance() - drained);
        long required = cost * MICROS;
        boolean allowed = occupied + required <= LIMIT * MICROS;
        long next = allowed ? occupied + required : occupied;
        long wait = allowed ? 0 : RateLimitAlgorithm.ceilDivide(occupied + required - LIMIT * MICROS, 1000);
        // Admission policing: track occupied capacity without queueing business work.
        return RateLimitAlgorithm.decision(allowed, BigDecimal.valueOf(LIMIT * MICROS - next, 6), wait,
                new State(next, 0, 0, 0, now));
    }
}
