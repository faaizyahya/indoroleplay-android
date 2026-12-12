package host.runtimebridge;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;

/** Requirements and phase deadlines for one synthetic runtime start request. */
public record RuntimeRequest(
        Set<RuntimeCapabilities.Feature> requiredCapabilities,
        String correlationId,
        long startupTimeoutNanos,
        long initializationTimeoutNanos,
        long firstFrameTimeoutNanos) {
    public RuntimeRequest {
        Objects.requireNonNull(requiredCapabilities, "requiredCapabilities");
        Objects.requireNonNull(correlationId, "correlationId");
        EnumSet<RuntimeCapabilities.Feature> copy = requiredCapabilities.isEmpty()
                ? EnumSet.noneOf(RuntimeCapabilities.Feature.class)
                : EnumSet.copyOf(requiredCapabilities);
        requiredCapabilities = Collections.unmodifiableSet(copy);
        if (correlationId.isBlank() || correlationId.length() > 128)
            throw new IllegalArgumentException("invalid correlationId");
        if (startupTimeoutNanos <= 0 || initializationTimeoutNanos <= 0 || firstFrameTimeoutNanos <= 0)
            throw new IllegalArgumentException("all phase timeouts must be positive");
    }
}
