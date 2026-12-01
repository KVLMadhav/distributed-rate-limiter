package dev.learning.limiter;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(LimiterConfiguration.Settings.class)
public class LimiterConfiguration {
    @ConfigurationProperties(prefix = "rate-limiter")
    public record Settings(AlgorithmType algorithm) {
        public Settings {
            if (algorithm == null) algorithm = AlgorithmType.TOKEN_BUCKET;
        }
    }

    @Bean
    RateLimitAlgorithm rateLimitAlgorithm(Settings settings) {
        // Create one strategy at startup. A misspelled enum fails configuration binding.
        return switch (settings.algorithm()) {
            case TOKEN_BUCKET -> new TokenBucketAlgorithm();
            case LEAKY_BUCKET -> new LeakyBucketAlgorithm();
            case FIXED_WINDOW -> new FixedWindowAlgorithm();
            case SLIDING_WINDOW_LOG -> new SlidingWindowLogAlgorithm();
            case SLIDING_WINDOW_COUNTER -> new SlidingWindowCounterAlgorithm();
        };
    }
}
