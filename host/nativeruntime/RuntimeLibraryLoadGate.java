package host.nativeruntime;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Fail-closed, single-attempt native library loading gate; it never initializes gameplay. */
public final class RuntimeLibraryLoadGate {
    public enum State { NEW, LOADING, LOADED, FAILED, FAILED_PARTIAL, CANCELLED }

    @FunctionalInterface
    public interface LibraryLoader { void load(String libraryBaseName) throws Exception; }

    public record Outcome(State state, List<String> loadedLibraries, List<String> diagnostics) {
        public Outcome {
            loadedLibraries = List.copyOf(loadedLibraries);
            diagnostics = List.copyOf(diagnostics);
        }
        public boolean librariesLoaded() { return state == State.LOADED; }
        public String diagnostic() { return String.join("; ", diagnostics); }
    }

    private State state = State.NEW;
    private boolean cancelled;
    private Outcome outcome;

    /**
     * Validates the complete package before loading any library. A partial dlopen sequence cannot
     * be rolled back by Android; on failure the process remains disabled and the loaded prefix is
     * retained in the outcome. A caller must restart the process before retrying after that case.
     */
    public Outcome load(Path abiDirectory, boolean rightsAuthorized, boolean verifiedDataReady,
                        LibraryLoader loader) {
        Objects.requireNonNull(loader, "loader");
        synchronized (this) {
            if (!rightsAuthorized) return denied("rights authorization is required");
            if (!verifiedDataReady) return denied("verified game data is required");
            if (state != State.NEW) return outcome == null
                    ? new Outcome(state, List.of(), List.of("runtime loading is already in progress")) : outcome;
            if (cancelled) {
                state = State.CANCELLED;
                outcome = new Outcome(state, List.of(), List.of("runtime library loading was cancelled"));
                return outcome;
            }
            state = State.LOADING;
        }

        RuntimeDependencyPackage.Validation validation;
        try {
            validation = RuntimeDependencyPackage.inspect(abiDirectory);
        } catch (RuntimeException inspectionFailure) {
            return settle(State.FAILED, List.of(), List.of("runtime package inspection failed ("
                    + inspectionFailure.getClass().getSimpleName() + ")"));
        }
        if (!validation.valid()) return settle(State.FAILED, List.of(), validation.errors());

        List<String> loaded = new ArrayList<>();
        for (String fileName : RuntimeDependencyPackage.LOAD_ORDER) {
            synchronized (this) {
                if (cancelled) {
                    State terminal = loaded.isEmpty() ? State.CANCELLED : State.FAILED_PARTIAL;
                    String message = loaded.isEmpty() ? "runtime library loading was cancelled"
                            : "loading cancelled after libraries were mapped; restart is required";
                    return settle(terminal, loaded, List.of(message));
                }
            }
            String baseName = fileName.substring(3, fileName.length() - 3);
            try {
                loader.load(baseName);
                loaded.add(fileName);
            } catch (Exception | LinkageError failure) {
                String type = failure.getClass().getSimpleName();
                String message = "loading " + fileName + " failed (" + type + ")";
                State terminal = loaded.isEmpty() ? State.FAILED : State.FAILED_PARTIAL;
                if (terminal == State.FAILED_PARTIAL)
                    message += "; previously loaded libraries remain mapped; restart is required";
                return settle(terminal, loaded, List.of(message));
            }
        }
        synchronized (this) {
            if (cancelled) {
                return settle(State.FAILED_PARTIAL, loaded,
                        List.of("loading cancelled after libraries were mapped; restart is required"));
            }
        }
        return settle(State.LOADED, loaded, List.of());
    }

    /** Cancellation is cooperative between library loads and never claims to unload mapped code. */
    public synchronized boolean cancel() {
        if (state != State.NEW && state != State.LOADING) return false;
        cancelled = true;
        return true;
    }

    public synchronized State state() { return state; }

    private synchronized Outcome settle(State next, List<String> loaded, List<String> diagnostics) {
        if (state != State.LOADING) return outcome;
        state = next;
        outcome = new Outcome(next, loaded, diagnostics);
        return outcome;
    }

    private Outcome denied(String diagnostic) {
        return new Outcome(State.NEW, List.of(), List.of(diagnostic));
    }
}
