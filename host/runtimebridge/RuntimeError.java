package host.runtimebridge;

import java.util.Objects;

/** Sanitized, stable error surface; never carries native pointers or secrets. */
public record RuntimeError(Code code, boolean retryable, String diagnostic) {
    public static final int MAX_DIAGNOSTIC_LENGTH = 256;

    public enum RetryDisposition { NEVER, AFTER_RECOVERY, WITH_BACKOFF, CLEANUP_FAILURE }

    public enum Code {
        INVALID_REQUEST, SESSION_BUSY, UNSUPPORTED_CAPABILITY, CAPABILITY_DENIED,
        STARTUP_TIMEOUT, INITIALIZATION_TIMEOUT, FIRST_FRAME_TIMEOUT, SURFACE_LOST,
        STALE_SESSION, INVALID_INPUT, INVALID_COMMAND_SEQUENCE, INVALID_EVENT_ORDER,
        START_FAILURE, INITIALIZATION_FAILURE, ADAPTER_FAILURE, UNSUPPORTED_ACTION,
        CLEANUP_FAILURE
    }

    public RuntimeError {
        Objects.requireNonNull(code, "code");
        Objects.requireNonNull(diagnostic, "diagnostic");
        RetryDisposition disposition = dispositionFor(code);
        retryable = disposition == RetryDisposition.AFTER_RECOVERY || disposition == RetryDisposition.WITH_BACKOFF;
        diagnostic = RuntimePayloadSanitizer.diagnostic(diagnostic);
    }

    public RetryDisposition retryDisposition() { return dispositionFor(code); }

    private static RetryDisposition dispositionFor(Code code) {
        return switch (code) {
            case INVALID_REQUEST, UNSUPPORTED_CAPABILITY, CAPABILITY_DENIED, STALE_SESSION,
                    INVALID_INPUT, INVALID_COMMAND_SEQUENCE, INVALID_EVENT_ORDER, UNSUPPORTED_ACTION -> RetryDisposition.NEVER;
            case SESSION_BUSY, SURFACE_LOST -> RetryDisposition.AFTER_RECOVERY;
            case STARTUP_TIMEOUT, INITIALIZATION_TIMEOUT, FIRST_FRAME_TIMEOUT, START_FAILURE,
                    INITIALIZATION_FAILURE, ADAPTER_FAILURE -> RetryDisposition.WITH_BACKOFF;
            case CLEANUP_FAILURE -> RetryDisposition.CLEANUP_FAILURE;
        };
    }

    public static RuntimeError of(Code code, boolean retryable, String diagnostic) {
        return new RuntimeError(code, retryable, diagnostic == null ? "" : diagnostic);
    }
}
