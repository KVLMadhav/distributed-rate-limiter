package dev.learning.limiter;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import dev.learning.limiter.RateLimitAlgorithm.Event;
import dev.learning.limiter.RateLimitAlgorithm.State;
import static org.junit.jupiter.api.Assertions.*;

class AlgorithmTest {
    private RateLimitAlgorithm algorithm(AlgorithmType type) {
        return new LimiterConfiguration().rateLimitAlgorithm(new LimiterConfiguration.Settings(type));
    }

    private State initial(AlgorithmType type, long now) {
        return new State(type == AlgorithmType.TOKEN_BUCKET ? 10_000_000 : 0, 0, 0, 0, now);
    }

    @ParameterizedTest
    @EnumSource(AlgorithmType.class)
    void weightedBurstSpendsAllOrNothingAndDenialPreservesCredit(AlgorithmType type) {
        var algorithm = algorithm(type);
        long now = 100_000;
        var state = initial(type, now);
        var events = new ArrayList<Event>();
        for (int i = 0; i < 3; i++) {
            var result = algorithm.evaluate(state, 3, now, events);
            assertTrue(result.allowed());
            assertEquals(0, result.remaining().compareTo(BigDecimal.valueOf(7 - i * 3)));
            state = result.state();
            events.add(new Event(now, 3));
        }
        var rejected = algorithm.evaluate(state, 3, now, events);
        assertFalse(rejected.allowed());
        assertEquals(0, rejected.remaining().compareTo(BigDecimal.ONE));
        assertTrue(rejected.retryAfterSeconds() > 0);
        var lastToken = algorithm.evaluate(rejected.state(), 1, now, events);
        assertTrue(lastToken.allowed(), "A rejected expensive call must not spend the last standard permit");
        assertEquals(0, lastToken.retryAfterSeconds());
    }

    @Test
    void tokenBucketRefillsFractionallyAndCapsAfterLongIdle() {
        var algorithm = algorithm(AlgorithmType.TOKEN_BUCKET);
        var empty = new State(0, 0, 0, 0, 100_000);
        var rejected = algorithm.evaluate(empty, 1, 100_999, List.of());
        assertFalse(rejected.allowed());
        assertEquals(new BigDecimal("0.999000"), rejected.remaining());
        assertTrue(algorithm.evaluate(rejected.state(), 1, 101_000, List.of()).allowed());
        assertEquals(new BigDecimal("7.000000"), algorithm.evaluate(empty, 3, 200_000, List.of()).remaining());
    }

    @Test
    void leakyBucketDrainsOccupiedCapacity() {
        var full = new State(10_000_000, 0, 0, 0, 100_000);
        assertFalse(algorithm(AlgorithmType.LEAKY_BUCKET).evaluate(full, 3, 102_999, List.of()).allowed());
        assertTrue(algorithm(AlgorithmType.LEAKY_BUCKET).evaluate(full, 3, 103_000, List.of()).allowed());
    }

    @Test
    void fixedWindowResetsExactlyAtBoundary() {
        var full = new State(0, 10, 0, 100_000, 109_999);
        var algorithm = algorithm(AlgorithmType.FIXED_WINDOW);
        assertFalse(algorithm.evaluate(full, 1, 109_999, List.of()).allowed());
        assertTrue(algorithm.evaluate(full, 3, 110_000, List.of()).allowed());
    }

    @Test
    void slidingLogWaitsUntilEnoughWeightedEventsExpire() {
        var events = List.of(new Event(101_000, 1), new Event(102_000, 3),
                new Event(103_000, 3), new Event(104_000, 3));
        var rejected = algorithm(AlgorithmType.SLIDING_WINDOW_LOG)
                .evaluate(initial(AlgorithmType.SLIDING_WINDOW_LOG, 105_000), 3, 105_000, events);
        assertFalse(rejected.allowed());
        assertEquals(7, rejected.retryAfterSeconds()); // First expiry releases only one token.
    }

    @Test
    void slidingCounterDecaysPreviousWindowAndClearsAfterIdle() {
        var fullPrevious = new State(0, 10, 0, 100_000, 109_999);
        var algorithm = algorithm(AlgorithmType.SLIDING_WINDOW_COUNTER);
        var rejected = algorithm.evaluate(fullPrevious, 3, 110_000, List.of());
        assertFalse(rejected.allowed());
        assertEquals(3, rejected.retryAfterSeconds());
        assertFalse(algorithm.evaluate(rejected.state(), 3, 112_999, List.of()).allowed());
        assertTrue(algorithm.evaluate(rejected.state(), 3, 113_000, List.of()).allowed());
        assertEquals(0, algorithm.evaluate(fullPrevious, 3, 130_000, List.of())
                .remaining().compareTo(BigDecimal.valueOf(7)));
    }

    @Test
    void slidingCounterCanNeedToWaitIntoTheNextWindow() {
        var fullCurrent = new State(0, 10, 0, 100_000, 105_000);
        var result = algorithm(AlgorithmType.SLIDING_WINDOW_COUNTER)
                .evaluate(fullCurrent, 3, 105_000, List.of());
        assertFalse(result.allowed());
        assertEquals(8, result.retryAfterSeconds());
    }
}
