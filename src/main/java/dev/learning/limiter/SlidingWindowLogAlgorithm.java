package dev.learning.limiter;

import java.math.BigDecimal;
import java.util.List;

public final class SlidingWindowLogAlgorithm implements RateLimitAlgorithm {
    public Decision evaluate(State s, int cost, long now, List<Event> events) {
        // Events are accepted checks in (now - window, now], oldest first.
        long used = events.stream().mapToLong(Event::cost).sum();
        boolean allowed = used + cost <= LIMIT;
        long wait = 0;
        if (!allowed) {
            long expiring = 0;
            for (Event event : events) {
                expiring += event.cost();
                if (used - expiring + cost <= LIMIT) {
                    wait = event.at() + WINDOW_MS - now;
                    break;
                }
            }
        }
        return RateLimitAlgorithm.decision(allowed, BigDecimal.valueOf(LIMIT - used - (allowed ? cost : 0)), wait,
                new State(0, 0, 0, 0, now));
    }
}
