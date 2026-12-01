package dev.learning.limiter;

import java.math.BigDecimal;

public record CheckResponse(
        boolean allowed,
        String clientId,
        Operation operation,
        int cost,
        BigDecimal remainingTokens,
        long retryAfterSeconds,
        AlgorithmType algorithm
) {}
