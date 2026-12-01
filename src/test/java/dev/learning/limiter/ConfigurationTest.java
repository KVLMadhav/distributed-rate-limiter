package dev.learning.limiter;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import static org.junit.jupiter.api.Assertions.*;

class ConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(LimiterConfiguration.class);

    @ParameterizedTest
    @EnumSource(AlgorithmType.class)
    void propertySelectsExactlyOneMatchingStrategy(AlgorithmType type) {
        runner.withPropertyValues("rate-limiter.algorithm=" + type).run(context -> {
            assertNull(context.getStartupFailure());
            assertEquals(type, context.getBean(LimiterConfiguration.Settings.class).algorithm());
            assertEquals(1, context.getBeansOfType(RateLimitAlgorithm.class).size());
            String expected = switch (type) {
                case TOKEN_BUCKET -> "TokenBucketAlgorithm";
                case LEAKY_BUCKET -> "LeakyBucketAlgorithm";
                case FIXED_WINDOW -> "FixedWindowAlgorithm";
                case SLIDING_WINDOW_LOG -> "SlidingWindowLogAlgorithm";
                case SLIDING_WINDOW_COUNTER -> "SlidingWindowCounterAlgorithm";
            };
            assertEquals(expected, context.getBean(RateLimitAlgorithm.class).getClass().getSimpleName());
        });
    }

    @Test
    void misspellingFailsStartup() {
        runner.withPropertyValues("rate-limiter.algorithm=TOKN_BUCKET")
                .run(context -> assertNotNull(context.getStartupFailure()));
    }

    @Test
    void missingPropertyDefaultsToTokenBucket() {
        runner.run(context -> assertInstanceOf(TokenBucketAlgorithm.class, context.getBean(RateLimitAlgorithm.class)));
    }
}
