package dev.learning.limiter;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

public record CheckRequest(
        @NotBlank @Pattern(regexp = "[A-Za-z0-9_-]{1,64}", message = "must use 1-64 letters, digits, _ or -")
        String clientId,
        @NotNull Operation operation
) {}
