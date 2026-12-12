package host.androidsurface;

import host.runtimebridge.RuntimeSession;
import host.runtimebridge.SurfaceHandle;

import java.util.ArrayDeque;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Deterministic host tests for non-blocking teardown requests, not Android lifecycle behavior. */
public final class SurfaceTeardownControllerTest {
    private static final long WAIT_SECONDS = 2;
    private int passed;

    public static void main(String[] args) throws Exception {
        SurfaceTeardownControllerTest tests = new SurfaceTeardownControllerTest();
        tests.surfaceCallbackReturnsWhileCleanupPending();
        tests.timeoutDoesNotReleaseNativeLease();
        tests.delayedDetachAcknowledgementReleasesExactlyOnce();
        tests.retiredGenerationRejectsAcquisition();
        tests.newGenerationWaitsForOldOwnership();
        tests.cleanupFailureRetainsLeaseAndDisablesRuntime();
        tests.activityDestructionDoesNotWaitForCleanup();
        tests.duplicateRequestsShareOneCleanup();
        System.out.println("PASS " + tests.passed + " teardown controller tests");
    }

    private void surfaceCallbackReturnsWhileCleanupPending() throws Exception {
        Fixture fixture = new Fixture();
        SurfaceLifetimeRegistry.Lease<String> lease = fixture.registry.acquire(fixture.handle);
        AtomicReference<SurfaceTeardownController.Operation> operation = new AtomicReference<>();
        CountDownLatch returned = new CountDownLatch(1);
        Thread callback = new Thread(() -> {
            operation.set(fixture.controller.request(fixture.handle, fixture.session, fixture::newCleanup));
            returned.countDown();
        }, "synthetic-surface-destroyed");
        callback.start();
        await(returned, "Surface callback waited for native cleanup");
        callback.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
        check(!callback.isAlive(), "Surface callback must return while cleanup is pending");
        check(fixture.registry.state(fixture.handle)
                        == SurfaceLifetimeRegistry.State.RETIRED_WAITING_FOR_NATIVE_RELEASE,
                "callback must retire the generation immediately");
        check(fixture.releases.get() == 0, "native lease must remain held after callback returns");
        check(operation.get().state() == SurfaceTeardownController.State.STOP_REQUESTED,
                "cleanup request must be observable");
        check(fixture.executor.pendingCount() == 1, "cleanup request must be queued once");
        lease.acknowledgeNativeUseResolved();
        lease.close();
        passed++;
    }

    private void timeoutDoesNotReleaseNativeLease() {
        Fixture fixture = new Fixture();
        SurfaceLifetimeRegistry.Lease<String> lease = fixture.registry.acquire(fixture.handle);
        SurfaceTeardownController.Operation operation = fixture.controller.request(
                fixture.handle, fixture.session, fixture::newCleanup);
        fixture.scheduler.fire();
        check(operation.state() == SurfaceTeardownController.State.TIMED_OUT_RETAINED,
                "timeout must expose a retained state");
        check(fixture.registry.state(fixture.handle) == SurfaceLifetimeRegistry.State.TIMED_OUT_RETAINED,
                "timeout must not mark the Surface released");
        check(fixture.releases.get() == 0, "timeout must not release the native lease");
        check(fixture.disabled.get(), "timeout must disable further runtime loading");
        expectIllegalState(() -> fixture.registry.acquire(fixture.nextHandle()),
                "new generation must remain blocked after timeout");
        lease.acknowledgeNativeUseResolved();
        lease.close();
        passed++;
    }

    private void delayedDetachAcknowledgementReleasesExactlyOnce() {
        Fixture fixture = new Fixture();
        SurfaceLifetimeRegistry.Lease<String> lease = fixture.registry.acquire(fixture.handle);
        SurfaceTeardownController.Operation operation = fixture.controller.request(
                fixture.handle, fixture.session, fixture::newCleanup);
        fixture.executor.runNext();
        check(operation.state() == SurfaceTeardownController.State.CLEANUP_PENDING,
                "adapter cleanup must be pending until native acknowledgement");
        CompletableFuture<Void> ack = fixture.cleanup.get();
        check(fixture.releases.get() == 0, "pending native detach must retain resource");
        lease.acknowledgeNativeUseResolved();
        lease.close();
        ack.complete(null);
        check(operation.state() == SurfaceTeardownController.State.RELEASED,
                "late native acknowledgement must settle teardown as released");
        lease.close();
        check(fixture.releases.get() == 1, "duplicate close must not release twice");
        passed++;
    }

    private void retiredGenerationRejectsAcquisition() {
        Fixture fixture = new Fixture();
        fixture.registry.retire(fixture.handle);
        check(fixture.registry.state(fixture.handle) == SurfaceLifetimeRegistry.State.RELEASED,
                "unleased retired generation should release immediately");
        expectIllegalState(() -> fixture.registry.acquire(fixture.handle),
                "retired generation must reject a stale attach");
        passed++;
    }

    private void newGenerationWaitsForOldOwnership() {
        Fixture fixture = new Fixture();
        SurfaceLifetimeRegistry.Lease<String> oldLease = fixture.registry.acquire(fixture.handle);
        fixture.registry.retire(fixture.handle);
        SurfaceHandle next = fixture.nextHandle();
        expectIllegalState(() -> fixture.registry.acquire(next),
                "new generation must not attach before old native ownership resolves");
        oldLease.acknowledgeNativeUseResolved();
        oldLease.close();
        try (SurfaceLifetimeRegistry.Lease<String> newLease = fixture.registry.acquire(next)) {
            check(newLease.resource().equals("surface-2"), "new generation should attach after old release");
            newLease.acknowledgeNativeUseResolved();
        }
        passed++;
    }

    private void cleanupFailureRetainsLeaseAndDisablesRuntime() {
        Fixture fixture = new Fixture();
        SurfaceLifetimeRegistry.Lease<String> lease = fixture.registry.acquire(fixture.handle);
        SurfaceTeardownController.Operation operation = fixture.controller.request(
                fixture.handle, fixture.session, () -> {
                    CompletableFuture<Void> failed = new CompletableFuture<>();
                    fixture.cleanup.set(failed);
                    return failed;
                });
        fixture.executor.runNext();
        fixture.cleanup.get().completeExceptionally(new IllegalStateException("synthetic detach failure"));
        check(operation.state() == SurfaceTeardownController.State.CLEANUP_FAILED_RETAINED,
                "cleanup failure must remain visible");
        check(fixture.registry.state(fixture.handle) == SurfaceLifetimeRegistry.State.CLEANUP_FAILED_RETAINED,
                "failed cleanup must retain the Surface generation");
        check(fixture.releases.get() == 0, "failed cleanup must not release the resource");
        check(fixture.disabled.get(), "cleanup failure must disable runtime loading");
        expectIllegalState(() -> fixture.registry.acquire(fixture.nextHandle()),
                "failed old generation must block a new native attach");
        lease.acknowledgeNativeUseResolved();
        lease.close();
        passed++;
    }

    private void activityDestructionDoesNotWaitForCleanup() throws Exception {
        Fixture fixture = new Fixture();
        SurfaceLifetimeRegistry.Lease<String> lease = fixture.registry.acquire(fixture.handle);
        CountDownLatch activityReturned = new CountDownLatch(1);
        AtomicReference<SurfaceTeardownController.Operation> result = new AtomicReference<>();
        Thread activityDestroy = new Thread(() -> {
            result.set(fixture.controller.request(fixture.handle, fixture.session, fixture::newCleanup));
            activityReturned.countDown();
        }, "synthetic-activity-destroy");
        activityDestroy.start();
        await(activityReturned, "Activity destruction waited on native cleanup");
        activityDestroy.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
        check(!activityDestroy.isAlive(), "Activity destruction callback must return promptly");
        check(!result.get().outcome().toCompletableFuture().isDone(),
                "callback return must not imply native cleanup completion");
        check(fixture.releases.get() == 0, "surface must remain retained after Activity callback returns");
        lease.acknowledgeNativeUseResolved();
        lease.close();
        passed++;
    }

    private void duplicateRequestsShareOneCleanup() {
        Fixture fixture = new Fixture();
        SurfaceLifetimeRegistry.Lease<String> lease = fixture.registry.acquire(fixture.handle);
        SurfaceTeardownController.Operation first = fixture.controller.request(
                fixture.handle, fixture.session, fixture::newCleanup);
        SurfaceTeardownController.Operation duplicate = fixture.controller.request(
                fixture.handle, fixture.session, fixture::newCleanup);
        check(first == duplicate, "duplicate session teardown must return the original operation");
        check(fixture.executor.pendingCount() == 1, "duplicate teardown must enqueue one cleanup only");
        check(fixture.scheduler.scheduledCount() == 1, "duplicate teardown must install one timeout only");
        lease.acknowledgeNativeUseResolved();
        lease.close();
        passed++;
    }

    private static void await(CountDownLatch latch, String message) throws InterruptedException {
        if (!latch.await(WAIT_SECONDS, TimeUnit.SECONDS)) throw new AssertionError(message);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void expectIllegalState(Runnable operation, String message) {
        try { operation.run(); }
        catch (IllegalStateException expected) { return; }
        throw new AssertionError(message);
    }

    private static final class ManualExecutor implements java.util.concurrent.Executor {
        private final ArrayDeque<Runnable> queue = new ArrayDeque<>();
        @Override public synchronized void execute(Runnable command) {
            if (!queue.isEmpty()) throw new java.util.concurrent.RejectedExecutionException("full");
            queue.add(command);
        }
        synchronized int pendingCount() { return queue.size(); }
        void runNext() {
            Runnable next;
            synchronized (this) { next = queue.remove(); }
            next.run();
        }
    }

    private static final class ManualScheduler implements SurfaceTeardownController.Scheduler {
        private Runnable callback;
        private int scheduled;
        @Override public SurfaceTeardownController.Cancellable schedule(long delayMillis, Runnable task) {
            if (delayMillis != 5_000) throw new AssertionError("unexpected cleanup timeout");
            callback = task;
            scheduled++;
            return () -> { };
        }
        void fire() { callback.run(); }
        int scheduledCount() { return scheduled; }
    }

    private static final class Fixture {
        final SurfaceLifetimeRegistry<String> registry = new SurfaceLifetimeRegistry<>();
        final AtomicInteger releases = new AtomicInteger();
        final AtomicBoolean disabled = new AtomicBoolean();
        final AtomicReference<CompletableFuture<Void>> cleanup = new AtomicReference<>();
        final ManualExecutor executor = new ManualExecutor();
        final ManualScheduler scheduler = new ManualScheduler();
        final RuntimeSession session = new RuntimeSession(1, 1);
        final SurfaceHandle handle = registry.register("surface", 1, "surface-1", ignored -> releases.incrementAndGet());
        final SurfaceTeardownController controller = new SurfaceTeardownController(
                registry, executor, scheduler, 5_000, (session, state) -> disabled.set(true));

        CompletionStage<Void> newCleanup() {
            CompletableFuture<Void> result = new CompletableFuture<>();
            cleanup.set(result);
            return result;
        }
        SurfaceHandle nextHandle() {
            return registry.register("surface", 2, "surface-2", ignored -> releases.incrementAndGet());
        }
    }
}
