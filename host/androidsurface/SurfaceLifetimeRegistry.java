package host.androidsurface;

import host.runtimebridge.SurfaceHandle;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/** Host-testable ownership ledger for a platform surface retained across asynchronous cleanup. */
public final class SurfaceLifetimeRegistry<T> {
    public enum State {
        UNKNOWN, AVAILABLE, LEASED, RETIRING, RETIRED_WAITING_FOR_NATIVE_RELEASE,
        DETACH_ACKNOWLEDGED, TIMED_OUT_RETAINED, CLEANUP_FAILED_RETAINED, RELEASED
    }

    @FunctionalInterface public interface Releaser<T> { void release(T resource); }

    private static final class Entry<T> {
        final SurfaceHandle handle;
        final T resource;
        final Releaser<T> releaser;
        int leases;
        boolean retired;
        boolean released;
        State state = State.AVAILABLE;

        Entry(SurfaceHandle handle, T resource, Releaser<T> releaser) {
            this.handle = handle;
            this.resource = resource;
            this.releaser = releaser;
        }
    }

    private final Map<SurfaceHandle, Entry<T>> entries = new HashMap<>();
    private SurfaceHandle lastHandle;
    private State lastState = State.UNKNOWN;

    public synchronized SurfaceHandle register(String token, long generation, T resource, Releaser<T> releaser) {
        Objects.requireNonNull(resource, "resource");
        Objects.requireNonNull(releaser, "releaser");
        SurfaceHandle handle = new SurfaceHandle(token, generation);
        if (entries.containsKey(handle)) throw new IllegalStateException("surface identity already registered");
        entries.put(handle, new Entry<>(handle, resource, releaser));
        lastHandle = handle;
        lastState = State.AVAILABLE;
        return handle;
    }

    public synchronized Lease<T> acquire(SurfaceHandle handle) {
        Entry<T> entry = entries.get(Objects.requireNonNull(handle, "handle"));
        if (entry == null || entry.retired || entry.released)
            throw new IllegalStateException("surface identity is stale or retired");
        for (Entry<T> previous : entries.values()) {
            if (previous.retired && previous.leases > 0)
                throw new IllegalStateException("previous native surface generation is still owned");
        }
        entry.leases++;
        entry.state = State.LEASED;
        lastHandle = handle;
        lastState = entry.state;
        return new Lease<>(this, entry);
    }

    /** Stops new leases immediately; resource release waits for every existing lease to close. */
    public void retire(SurfaceHandle handle) {
        Entry<T> release = null;
        synchronized (this) {
            Entry<T> entry = entries.get(handle);
            if (entry == null || entry.retired) return;
            entry.retired = true;
            entry.state = State.RETIRING;
            if (entry.leases == 0) release = markReleased(entry);
            else entry.state = State.RETIRED_WAITING_FOR_NATIVE_RELEASE;
            lastHandle = handle;
            lastState = entry.state;
        }
        releaseOutsideLock(release);
    }

    public void markTimedOut(SurfaceHandle handle) { markRetained(handle, State.TIMED_OUT_RETAINED); }

    public void markCleanupFailed(SurfaceHandle handle) { markRetained(handle, State.CLEANUP_FAILED_RETAINED); }

    private synchronized void markRetained(SurfaceHandle handle, State state) {
        Entry<T> entry = entries.get(handle);
        if (entry == null || entry.released) return;
        entry.state = state;
        lastHandle = handle;
        lastState = state;
    }

    public synchronized State state(SurfaceHandle handle) {
        Entry<T> entry = entries.get(handle);
        if (entry != null) return entry.state;
        return handle != null && handle.equals(lastHandle) ? lastState : State.UNKNOWN;
    }

    private void closeLease(Entry<T> entry) {
        Entry<T> release = null;
        synchronized (this) {
            if (entry.released) return;
            if (entry.leases <= 0) throw new IllegalStateException("surface lease underflow");
            entry.leases--;
            if (entry.retired && entry.leases == 0) release = markReleased(entry);
            else {
                entry.state = entry.leases == 0 ? State.AVAILABLE : State.LEASED;
                lastHandle = entry.handle;
                lastState = entry.state;
            }
        }
        releaseOutsideLock(release);
    }

    private synchronized void acknowledgeNativeUseResolved(Entry<T> entry) {
        if (entry.released) throw new IllegalStateException("surface lease is already released");
        entry.state = State.DETACH_ACKNOWLEDGED;
        lastHandle = entry.handle;
        lastState = entry.state;
    }

    private Entry<T> markReleased(Entry<T> entry) {
        if (entry.released) return null;
        entry.released = true;
        entry.state = State.RELEASED;
        lastHandle = entry.handle;
        lastState = entry.state;
        entries.remove(entry.handle, entry);
        return entry;
    }

    private void releaseOutsideLock(Entry<T> entry) {
        if (entry != null) entry.releaser.release(entry.resource);
    }

    public static final class Lease<T> implements AutoCloseable {
        private final SurfaceLifetimeRegistry<T> owner;
        private final Entry<T> entry;
        private final AtomicBoolean closed = new AtomicBoolean();
        private final AtomicBoolean nativeUseResolved = new AtomicBoolean();

        private Lease(SurfaceLifetimeRegistry<T> owner, Entry<T> entry) {
            this.owner = owner;
            this.entry = entry;
        }

        public SurfaceHandle handle() { return entry.handle; }
        /** Call only after native detach or full native release has synchronously acknowledged quiescence. */
        public synchronized void acknowledgeNativeUseResolved() {
            if (closed.get()) throw new IllegalStateException("surface lease is closed");
            if (!nativeUseResolved.get()) {
                owner.acknowledgeNativeUseResolved(entry);
                nativeUseResolved.set(true);
            }
        }
        public T resource() {
            if (closed.get()) throw new IllegalStateException("surface lease is closed");
            return entry.resource;
        }
        @Override public synchronized void close() {
            if (!nativeUseResolved.get())
                throw new IllegalStateException("native Surface release was not acknowledged");
            if (closed.compareAndSet(false, true)) owner.closeLease(entry);
        }
    }
}
