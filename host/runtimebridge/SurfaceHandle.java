package host.runtimebridge;

import java.util.Objects;

/** Opaque synthetic surface identity; deliberately contains no platform handle. */
public record SurfaceHandle(String token, long generation) {
    public SurfaceHandle {
        Objects.requireNonNull(token, "token");
        if (token.isBlank() || token.length() > 128 || generation <= 0)
            throw new IllegalArgumentException("invalid surface token or generation");
    }
}
