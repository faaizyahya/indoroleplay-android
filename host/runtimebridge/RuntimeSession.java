package host.runtimebridge;

/** Process-local lease identity; contains no runtime or entity handle. */
public record RuntimeSession(long sessionId, long generation) {
    public RuntimeSession {
        if (sessionId <= 0 || generation <= 0)
            throw new IllegalArgumentException("sessionId and generation must be positive");
    }
}
