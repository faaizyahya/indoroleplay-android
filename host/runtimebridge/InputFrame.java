package host.runtimebridge;

import java.util.Objects;

/** Semantic control sample. Axes are normalized and independent of engine units. */
public record InputFrame(
        RuntimeSession session,
        long sequence,
        long timestampNanos,
        double moveForward,
        double moveStrafe,
        double lookYaw,
        double lookPitch,
        boolean sprint,
        boolean jump) {
    public InputFrame {
        Objects.requireNonNull(session, "session");
        if (sequence <= 0 || timestampNanos < 0)
            throw new IllegalArgumentException("invalid input sequence or timestamp");
        axis(moveForward, "moveForward");
        axis(moveStrafe, "moveStrafe");
        axis(lookYaw, "lookYaw");
        axis(lookPitch, "lookPitch");
    }

    private static void axis(double value, String name) {
        if (!Double.isFinite(value) || value < -1.0 || value > 1.0)
            throw new IllegalArgumentException(name + " must be finite and normalized");
    }
}
