package id.indoroleplay.android;

import android.app.Application;

import host.androidsurface.SurfaceTeardownController;
import host.runtimebridge.RuntimeBootstrap;
import host.runtimebridge.RuntimeLifecycleCoordinator;
import host.runtimebridge.RuntimeSession;
import host.runtimebridge.SurfaceHandle;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/** Owns the process-level bridge; Activities only own Android view and Surface lifetimes. */
public final class IndoRoleplayApplication extends Application {
    private static final long CLEANUP_TIMEOUT_MILLIS = 5_000;

    private SurfaceRegistry surfaces;
    private GameDataManager gameData;
    private NativeRuntimeAdapter adapter;
    private ScheduledExecutorService timers;
    private ThreadPoolExecutor cleanupDispatcher;
    private SurfaceTeardownController teardowns;
    private final Object runtimeGate = new Object();
    private volatile RuntimeLifecycleCoordinator runtime;
    private CompletableFuture<Void> closing;
    private volatile boolean processTerminating;

    @Override public void onCreate() {
        super.onCreate();
        surfaces = new SurfaceRegistry();
        gameData = new GameDataManager(this);
        // No candidate library or rights evidence is supplied in this phase.
        adapter = new NativeRuntimeAdapter(surfaces, NativeRuntimeJni.disabled());
        timers = new ScheduledThreadPoolExecutor(1, daemonFactory("indoroleplay-runtime-deadlines"));
        cleanupDispatcher = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(1), daemonFactory("indoroleplay-surface-cleanup"),
                new ThreadPoolExecutor.AbortPolicy());
        runtime = createRuntimeCoordinator();
        teardowns = new SurfaceTeardownController(surfaces.lifetimes(), cleanupDispatcher,
                (delayMillis, callback) -> {
                    ScheduledFuture<?> future = timers.schedule(callback, delayMillis, TimeUnit.MILLISECONDS);
                    return () -> future.cancel(false);
                }, CLEANUP_TIMEOUT_MILLIS, (session, state) -> {
                    adapter.disableRuntime();
                    if (state == SurfaceTeardownController.State.TIMED_OUT_RETAINED)
                        adapter.markTimedOut(session);
                    else
                        adapter.markCleanupFailed(session);
                });
    }

    @Override public void onTerminate() {
        // Best-effort for emulator/test processes. Production Android may kill a process without
        // this callback; Activity and Surface teardown use the same asynchronous path.
        processTerminating = true;
        requestRuntimeTeardown(null, null);
        super.onTerminate();
    }

    SurfaceRegistry surfaces() { return surfaces; }
    GameDataManager gameData() { return gameData; }
    NativeRuntimeAdapter adapter() { return adapter; }
    RuntimeBootstrap runtime() { return runtime; }
    boolean runtimeAvailable() { return adapter.runtimeLibraryAvailable(); }
    void bindNativeRuntimeHost(com.nvidia.devtech.NvEventQueueActivity host) { adapter.bindHost(host); }

    SurfaceTeardownController.Operation requestRuntimeTeardown(SurfaceHandle surface, RuntimeSession session) {
        if (session != null) adapter.markStopRequested(session);
        return teardowns.request(surface, session, this::shutdownCurrentCoordinator);
    }

    private CompletionStage<Void> shutdownCurrentCoordinator() {
        RuntimeLifecycleCoordinator closingCoordinator;
        CompletableFuture<Void> result;
        synchronized (runtimeGate) {
            if (closing != null && !closing.isDone()) return closing;
            closingCoordinator = runtime;
            runtime = null;
            result = new CompletableFuture<>();
            closing = result;
        }
        if (closingCoordinator == null) {
            result.completeExceptionally(new IllegalStateException("runtime coordinator is unavailable"));
            return result;
        }
        try {
            closingCoordinator.shutdownAsync().whenComplete((ignored, failure) -> {
                adapter.coordinatorStopped();
                if (failure != null || adapter.hasRetainedNativeOwnership()) {
                    adapter.disableRuntime();
                    result.completeExceptionally(new IllegalStateException(
                            "runtime cleanup did not release native ownership", failure));
                    return;
                }
                synchronized (runtimeGate) {
                    if (!processTerminating && runtime == null) runtime = createRuntimeCoordinator();
                }
                result.complete(null);
                if (processTerminating) {
                    timers.shutdown();
                    cleanupDispatcher.shutdown();
                }
            });
        } catch (Throwable failure) {
            adapter.disableRuntime();
            result.completeExceptionally(failure);
        }
        return result;
    }

    private RuntimeLifecycleCoordinator createRuntimeCoordinator() {
        return new RuntimeLifecycleCoordinator(adapter, System::nanoTime, (deadlineNanos, task) -> {
            long delay = Math.max(0L, deadlineNanos - System.nanoTime());
            ScheduledFuture<?> future = timers.schedule(task, delay, TimeUnit.NANOSECONDS);
            return () -> future.cancel(false);
        });
    }

    private static ThreadFactory daemonFactory(String name) {
        return task -> { Thread thread = new Thread(task, name); thread.setDaemon(true); return thread; };
    }
}
