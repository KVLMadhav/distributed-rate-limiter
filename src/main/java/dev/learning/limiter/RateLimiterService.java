package dev.learning.limiter;

import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RateLimiterService {
    private final RateLimitRepository repository;
    private final RateLimitAlgorithm algorithm;
    private final AlgorithmType type;

    public RateLimiterService(RateLimitRepository repository, RateLimitAlgorithm algorithm,
                              LimiterConfiguration.Settings settings) {
        this.repository = repository;
        this.algorithm = algorithm;
        this.type = settings.algorithm();
    }

    @Transactional
    public CheckResponse check(CheckRequest request) {
        var state = repository.lock(request.clientId(), type);
        // Use the shared clock after locking; never move a client's logical time backward.
        long now = Math.max(state.updatedAt(), repository.databaseTime());
        var events = type == AlgorithmType.SLIDING_WINDOW_LOG
                ? repository.activeEvents(request.clientId(), now) : List.<RateLimitAlgorithm.Event>of();
        var result = algorithm.evaluate(state, request.operation().cost(), now, events);
        if (type == AlgorithmType.SLIDING_WINDOW_LOG && result.allowed()) {
            repository.appendEvent(request.clientId(), request.operation().cost(), now);
        }
        repository.save(request.clientId(), type, result.state());
        return new CheckResponse(result.allowed(), request.clientId(), request.operation(), request.operation().cost(),
                result.remaining(), result.retryAfterSeconds(), type);
    }
}
