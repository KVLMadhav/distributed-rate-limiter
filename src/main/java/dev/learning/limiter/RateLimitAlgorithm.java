package dev.learning.limiter;

import java.math.BigDecimal;
import java.util.List;

public interface RateLimitAlgorithm {
    long LIMIT = 10;
    long WINDOW_MS = 10_000;
    long MICROS = 1_000_000;

    Decision evaluate(State state, int cost, long now, List<Event> events);

    // Balance means available credit for token bucket, occupied capacity for leaky bucket.
    record State(long balance, long current, long previous, long windowStart, long updatedAt) {}
    record Event(long at, int cost) {}
    record Decision(boolean allowed, BigDecimal remaining, long retryAfterSeconds, State state) {}

    static long ceilDivide(long value, long divisor) {
        return value / divisor + (value % divisor == 0 ? 0 : 1);
    }

    static Decision decision(boolean allowed, BigDecimal remaining, long waitMs, State state) {
        return new Decision(allowed, remaining, allowed ? 0 : Math.max(1, ceilDivide(waitMs, 1000)), state);
    }
}
