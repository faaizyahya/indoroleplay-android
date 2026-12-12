package id.indoroleplay.android;

import android.view.Surface;

import host.androidsurface.SurfaceLifetimeRegistry;
import host.androidsurface.SurfaceLifetimeRegistry.State;
import host.runtimebridge.SurfaceHandle;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/** Keeps a strong reference to the holder-owned Surface until native ownership is resolved. */
final class SurfaceRegistry {
    private final AtomicLong nextGeneration = new AtomicLong();
    private final SurfaceLifetimeRegistry<Surface> lifetimes = new SurfaceLifetimeRegistry<>();

    SurfaceHandle attach(Surface borrowedSurface) {
        if (borrowedSurface == null || !borrowedSurface.isValid())
            throw new IllegalArgumentException("surface is not valid");
        // Android exposes no public Surface(Surface) constructor. Keep the holder-owned wrapper;
        // an enabled JNI adapter must retain its own ANativeWindow reference during attach.
        return lifetimes.register(UUID.randomUUID().toString(), nextGeneration.incrementAndGet(),
                borrowedSurface, ignored -> { });
    }

    SurfaceLifetimeRegistry.Lease<Surface> acquire(SurfaceHandle handle) {
        return lifetimes.acquire(handle);
    }

    /** Immediately blocks new runtime starts; existing native ownership releases it after detach. */
    void retire(SurfaceHandle handle) { lifetimes.retire(handle); }

    void markTimedOut(SurfaceHandle handle) { lifetimes.markTimedOut(handle); }

    void markCleanupFailed(SurfaceHandle handle) { lifetimes.markCleanupFailed(handle); }

    State state(SurfaceHandle handle) { return lifetimes.state(handle); }

    SurfaceLifetimeRegistry<Surface> lifetimes() { return lifetimes; }
}
