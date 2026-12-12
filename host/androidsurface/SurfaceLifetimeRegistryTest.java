package host.androidsurface;

import host.runtimebridge.SurfaceHandle;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Deterministic host tests for ownership ordering only; these do not emulate Android Surface behavior. */
public final class SurfaceLifetimeRegistryTest {
    private static final long TIMEOUT_SECONDS = 3;
    private int passed;

    public static void main(String[] args) throws Exception {
        new SurfaceLifetimeRegistryTest().run();
    }

    private void run() throws Exception {
        retiredSurfaceWaitsForNativeDetachLease();
        retirementWinsAgainstConcurrentAcquire();
        newGenerationWaitsForOldNativeOwnership();
        System.out.println("PASS " + passed + " surface lifetime tests");
    }

    private void retiredSurfaceWaitsForNativeDetachLease() throws Exception {
        SurfaceLifetimeRegistry<String> registry = new SurfaceLifetimeRegistry<>();
        AtomicInteger releases = new AtomicInteger();
        SurfaceHandle handle = registry.register("surface-a", 1, "synthetic-surface", ignored -> releases.incrementAndGet());
        SurfaceLifetimeRegistry.Lease<String> lease = registry.acquire(handle);
        check(lease.resource().equals("synthetic-surface"), "lease must resolve its registered resource");

        registry.retire(handle);
        check(registry.state(handle) == SurfaceLifetimeRegistry.State.RETIRED_WAITING_FOR_NATIVE_RELEASE,
                "retirement must be visible before cleanup completes");
        check(releases.get() == 0, "retired resource must remain retained while native detach lease is open");
        expectIllegalState(() -> registry.acquire(handle), "retired surface must reject a new runtime lease");

        lease.acknowledgeNativeUseResolved();
        lease.close();
        lease.close();
        check(releases.get() == 1, "native detach completion must release the resource exactly once");
        expectIllegalState(lease::resource, "closed lease must not expose the resource");
        passed++;
    }

    private void retirementWinsAgainstConcurrentAcquire() throws Exception {
        SurfaceLifetimeRegistry<Object> registry = new SurfaceLifetimeRegistry<>();
        AtomicInteger releases = new AtomicInteger();
        Object surface = new Object();
        SurfaceHandle handle = registry.register("surface-b", 2, surface, ignored -> releases.incrementAndGet());
        CountDownLatch acquired = new CountDownLatch(1);
        CountDownLatch allowDetach = new CountDownLatch(1);
        CountDownLatch detached = new CountDownLatch(1);
        AtomicReference<Throwable> workerFailure = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try (SurfaceLifetimeRegistry.Lease<Object> lease = registry.acquire(handle)) {
                acquired.countDown();
                await(allowDetach, "test did not release detach gate");
                check(lease.resource() == surface, "in-flight detach retains the original resource");
                lease.acknowledgeNativeUseResolved();
                detached.countDown();
            } catch (Throwable failure) {
                workerFailure.set(failure);
            }
        }, "surface-lifetime-test-worker");
        worker.start();
        await(acquired, "worker did not acquire surface lease");

        registry.retire(handle);
        check(releases.get() == 0, "retirement must not release a resource during native detach");
        expectIllegalState(() -> registry.acquire(handle), "no lease may enter after retirement");
        allowDetach.countDown();
        await(detached, "worker did not finish simulated native detach");
        worker.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
        check(!worker.isAlive(), "surface lease worker must terminate");
        if (workerFailure.get() != null) throw new AssertionError("worker failed", workerFailure.get());
        check(releases.get() == 1, "resource release must follow detach and occur once");
        passed++;
    }

    private void newGenerationWaitsForOldNativeOwnership() {
        SurfaceLifetimeRegistry<String> registry = new SurfaceLifetimeRegistry<>();
        AtomicInteger released = new AtomicInteger();
        SurfaceHandle oldHandle = registry.register("same-view", 10, "old", ignored -> released.incrementAndGet());
        SurfaceLifetimeRegistry.Lease<String> oldLease = registry.acquire(oldHandle);
        registry.retire(oldHandle);
        SurfaceHandle newHandle = registry.register("same-view", 11, "new", ignored -> released.incrementAndGet());
        expectIllegalState(() -> registry.acquire(newHandle),
                "new surface generation must wait while retired native ownership remains");
        check(registry.state(oldHandle) == SurfaceLifetimeRegistry.State.RETIRED_WAITING_FOR_NATIVE_RELEASE,
                "old generation must expose retained cleanup state");

        oldLease.acknowledgeNativeUseResolved();
        oldLease.close();
        check(released.get() == 1, "old native generation must release before new acquisition");
        try (SurfaceLifetimeRegistry.Lease<String> newLease = registry.acquire(newHandle)) {
            check(newLease.resource().equals("new"), "new generation becomes acquirable after old release");
            newLease.acknowledgeNativeUseResolved();
        }
        passed++;
    }

    private static void await(CountDownLatch latch, String message) throws InterruptedException {
        if (!latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) throw new AssertionError(message);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void expectIllegalState(Runnable operation, String message) {
        try { operation.run(); }
        catch (IllegalStateException expected) { return; }
        throw new AssertionError(message);
    }
}
