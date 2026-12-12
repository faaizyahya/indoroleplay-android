package host.runtimebridge;

import java.util.Objects;

/** Lifecycle milestone or observation with sanitized source and correlation identity. */
public record RuntimeEvent(
        Source source,
        Type type,
        RuntimeSession session,
        long eventSequence,
        long observedAtNanos,
        RuntimeBootstrap.State state,
        RuntimeCapabilities capabilities,
        String actionId,
        long actionSequence,
        RuntimeError error) {
    public enum Source { ADAPTER, COORDINATOR }
    public enum Type {
        RUNTIME_LOADED, INITIALIZED, FIRST_FRAME_PRESENTED, GAMEPLAY_OBSERVATION,
        ACTION_OBSERVED, SURFACE_LOST, RUNTIME_FAILED,
        STATE_CHANGED, GAMEPLAY_READY, ACTION_CANCELLED
    }

    public RuntimeEvent {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(session, "session");
        if (eventSequence <= 0 || observedAtNanos < 0)
            throw new IllegalArgumentException("invalid event sequence or time");
        if (type == Type.INITIALIZED && capabilities == null)
            throw new IllegalArgumentException("INITIALIZED requires capabilities");
        if (type == Type.ACTION_OBSERVED) {
            actionId = RuntimePayloadSanitizer.identity(actionId, "actionId", 64);
            if (actionSequence <= 0) throw new IllegalArgumentException("ACTION_OBSERVED requires action identity");
        } else if (actionId != null) {
            throw new IllegalArgumentException("unexpected actionId");
        }
        if ((capabilities != null) != (type == Type.INITIALIZED)
                || (type == Type.ACTION_CANCELLED ? actionSequence <= 0 : type != Type.ACTION_OBSERVED && actionSequence != 0)
                || (type == Type.ACTION_CANCELLED && source != Source.COORDINATOR)
                || (error != null && type != Type.RUNTIME_FAILED && type != Type.STATE_CHANGED))
            throw new IllegalArgumentException("unexpected event payload");
        if (type == Type.RUNTIME_FAILED && error == null)
            throw new IllegalArgumentException("RUNTIME_FAILED requires error");
        if (source == Source.ADAPTER && (type == Type.STATE_CHANGED || type == Type.GAMEPLAY_READY))
            throw new IllegalArgumentException("adapter cannot emit coordinator state");
        if (source == Source.COORDINATOR && type != Type.STATE_CHANGED && type != Type.GAMEPLAY_READY && type != Type.ACTION_CANCELLED)
            throw new IllegalArgumentException("coordinator event must be state event");
        if ((type == Type.STATE_CHANGED || type == Type.GAMEPLAY_READY) != (state != null))
            throw new IllegalArgumentException("state payload mismatch");
    }

    public static RuntimeEvent adapter(Type type, RuntimeSession session, long seq, long time,
                                       RuntimeCapabilities caps, String actionId, long actionSeq,
                                       RuntimeError error) {
        return new RuntimeEvent(Source.ADAPTER, type, session, seq, time, null, caps, actionId, actionSeq, error);
    }

    public static RuntimeEvent state(Type type, RuntimeBootstrap.State state, RuntimeSession session,
                                     long seq, long time, RuntimeError error) {
        return new RuntimeEvent(Source.COORDINATOR, type, session, seq, time, state, null, null, 0, error);
    }


}

/** Package-private canonical boundary shared by externally visible runtime records. */
final class RuntimePayloadSanitizer {
    private static final int MAX_DIAGNOSTIC = 256;

    private RuntimePayloadSanitizer() { }

    static String version(String value) {
        Objects.requireNonNull(value, "runtimeVersion");
        if (value.length() > 96 || value.chars().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("invalid runtimeVersion");
        String normalized = value.trim();
        if (normalized.length() > 64 || !normalized.matches("[A-Za-z0-9][A-Za-z0-9.+_-]*")
                || normalized.matches("(?i).*(?:token|password|secret|credential|bearer|api[_-]?key).*")
                || normalized.matches("(?i).*(?:0x[0-9a-f]+|[0-9a-f]{8,}).*"))
            throw new IllegalArgumentException("invalid runtimeVersion");
        return normalized;
    }

    static String identity(String value, String name, int max) {
        Objects.requireNonNull(value, name);
        if (value.length() == 0 || value.length() > max || !value.matches("[A-Za-z0-9][A-Za-z0-9_.:-]*"))
            throw new IllegalArgumentException("invalid " + name);
        return value;
    }

    static String diagnostic(String value) {
        Objects.requireNonNull(value, "diagnostic");
        if (value.length() > 1024 || value.matches("(?is).*(?:authorization|bearer|token|password|passwd|secret|credential|api[_-]?key).*"))
            return "Runtime diagnostic redacted";
        String safe = value
                .replaceAll("(?i)(password|passwd|token|secret|authorization|api[_-]?key)(\\s*[:=]\\s*)[^\\s,;]+", "$1$2[REDACTED]")
                .replaceAll("(?i)bearer\\s+[A-Za-z0-9._~+/=-]+", "Bearer [REDACTED]")
                .replaceAll("(?<![A-Za-z0-9])(?:[A-Za-z]:\\\\|/)[^\\s\\\"'<>|]+", "[PATH]")
                .replaceAll("(?<![A-Za-z0-9])(?:\\.{0,2}/)?(?:[A-Za-z0-9_.-]+/)+[A-Za-z0-9_.-]+", "[PATH]")
                .replaceAll("(?i)\\b(?:0x)?[0-9a-f]{8,16}\\b", "[ADDRESS]")
                .replaceAll("[\\p{Cntrl}]", " ").trim();
        if (safe.length() > MAX_DIAGNOSTIC) safe = safe.substring(0, MAX_DIAGNOSTIC);
        return safe;
    }
}
