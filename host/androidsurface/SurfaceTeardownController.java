package host.androidsurface;

import host.runtimebridge.RuntimeSession;
import host.runtimebridge.SurfaceHandle;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

/** Non-blocking, fail-closed request path shared by Activity and process teardown. */
public final class SurfaceTeardownController {
    public enum State {
        IDLE, STOP_REQUESTED, CLEANUP_PENDING, RELEASED,
        CLEANUP_FAILED_RETAINED, TIMED_OUT_RETAINED
    }

    @FunctionalInterface public interface Scheduler { Cancellable schedule(long delayMillis, Runnable callback); }
    @FunctionalInterface public interface Cancellable { void cancel(); }

    public static final class Operation {
        private final RuntimeSession session;
        private final SurfaceHandle surface;
        private final CompletableFuture<State> outcome = new CompletableFuture<>();
        private volatile State state;
        private volatile boolean actualCleanupSettled;
        private Cancellable timeout;

        private Operation(RuntimeSession session, SurfaceHandle surface, State initial) {
            this.session = session;
            this.surface = surface;
            this.state = initial;
        }
        public RuntimeSession session() { return session; }
        public SurfaceHandle surface() { return surface; }
        public State state() { return state; }
        /** Completes on cleanup success, failure, or timeout; late native acknowledgement updates state(). */
        public CompletionStage<State> outcome() { return outcome; }
        public boolean actualCleanupSettled() { return actualCleanupSettled; }

        private synchronized void installTimeout(Cancellable installed) {
            if (outcome.isDone()) installed.cancel();
            else timeout = installed;
        }
        private synchronized void cancelTimeout() {
            Cancellable pending = timeout;
            timeout = null;
            if (pending != null) pending.cancel();
        }
    }

    private final SurfaceLifetimeRegistry<?> surfaces;
    private final Executor cleanupDispatcher;
    private final Scheduler scheduler;
    private final BiConsumer<RuntimeSession, State> failClosed;
    private final long timeoutMillis;
    private final AtomicReference<Operation> current = new AtomicReference<>();

    public SurfaceTeardownController(SurfaceLifetimeRegistry<?> surfaces, Executor cleanupDispatcher,
                                     Scheduler scheduler, long timeoutMillis,
                                     BiConsumer<RuntimeSession, State> failClosed) {
        this.surfaces = Objects.requireNonNull(surfaces, "surfaces");
        this.cleanupDispatcher = Objects.requireNonNull(cleanupDispatcher, "cleanupDispatcher");
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.failClosed = Objects.requireNonNull(failClosed, "failClosed");
        if (timeoutMillis <= 0) throw new IllegalArgumentException("timeoutMillis must be positive");
        this.timeoutMillis = timeoutMillis;
    }

    /** Retires synchronously, then dispatches bridge cleanup without waiting on the caller. */
    public Operation request(SurfaceHandle surface, RuntimeSession session,
                             Supplier<? extends CompletionStage<?>> cleanup) {
        if (surface != null) surfaces.retire(surface);
        Operation prior = current.get();
        if (prior != null && Objects.equals(prior.session(), session)
                && (session != null || !prior.actualCleanupSettled()
                || (surface != null && Objects.equals(prior.surface(), surface)))) return prior;
        if (prior != null && !prior.actualCleanupSettled()) {
            return failedRetained(session, surface);
        }
        Operation operation = new Operation(session, surface, State.STOP_REQUESTED);
        if (!current.compareAndSet(prior, operation)) return request(surface, session, cleanup);
        try {
            Cancellable timer = scheduler.schedule(timeoutMillis, () -> timeout(operation));
            operation.installTimeout(Objects.requireNonNull(timer, "scheduler returned null handle"));
        } catch (Throwable schedulingFailure) {
            operation.state = State.CLEANUP_FAILED_RETAINED;
            if (surface != null) surfaces.markCleanupFailed(surface);
            failClosed.accept(session, State.CLEANUP_FAILED_RETAINED);
            operation.outcome.complete(State.CLEANUP_FAILED_RETAINED);
        }
        try {
            cleanupDispatcher.execute(() -> {
                if (operation.state() != State.TIMED_OUT_RETAINED)
                    operation.state = State.CLEANUP_PENDING;
                try {
                    CompletionStage<?> stage = Objects.requireNonNull(cleanup.get(), "cleanup returned null stage");
                    stage.whenComplete((ignored, failure) -> {
                        operation.actualCleanupSettled = true;
                        if (failure == null) succeed(operation);
                        else fail(operation);
                    });
                } catch (Throwable failure) {
                    operation.actualCleanupSettled = true;
                    fail(operation);
                }
            });
        } catch (RejectedExecutionException rejected) {
            fail(operation);
        }
        return operation;
    }

    public Operation currentOperation() { return current.get(); }

    private void timeout(Operation operation) {
        if (operation.actualCleanupSettled()) return;
        operation.state = State.TIMED_OUT_RETAINED;
        if (operation.surface() != null) surfaces.markTimedOut(operation.surface());
        failClosed.accept(operation.session(), State.TIMED_OUT_RETAINED);
        operation.outcome.complete(State.TIMED_OUT_RETAINED);
    }

    private void succeed(Operation operation) {
        operation.state = State.RELEASED;
        operation.cancelTimeout();
        operation.outcome.complete(State.RELEASED);
    }

    private void fail(Operation operation) {
        operation.state = State.CLEANUP_FAILED_RETAINED;
        if (operation.surface() != null) surfaces.markCleanupFailed(operation.surface());
        failClosed.accept(operation.session(), State.CLEANUP_FAILED_RETAINED);
        operation.cancelTimeout();
        operation.outcome.complete(State.CLEANUP_FAILED_RETAINED);
    }

    private Operation failedRetained(RuntimeSession session, SurfaceHandle surface) {
        Operation failed = new Operation(session, surface, State.CLEANUP_FAILED_RETAINED);
        failed.actualCleanupSettled = false;
        if (surface != null) surfaces.markCleanupFailed(surface);
        failClosed.accept(session, State.CLEANUP_FAILED_RETAINED);
        failed.outcome.complete(State.CLEANUP_FAILED_RETAINED);
        return failed;
    }
}
