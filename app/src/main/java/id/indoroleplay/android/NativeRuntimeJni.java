package id.indoroleplay.android;

import com.nvidia.devtech.NvEventQueueActivity;

import android.view.Surface;

import host.runtimebridge.InputFrame;
import host.runtimebridge.RuntimeAction;
import host.runtimebridge.RuntimeCapabilities;
import host.runtimebridge.RuntimeSession;
import host.nativeruntime.RuntimeLibraryLoadGate;

import java.io.File;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;

/** Session-aware Java adapter for the engine's legacy NvEventQueueActivity JNI API. */
final class NativeRuntimeJni {
    interface Callback {
        void onEvent(long sessionId, long generation, int type, long sequence, long timeNanos,
                     int capabilityMask, String runtimeVersion, int errorCode, String diagnostic,
                     String actionId, long actionSequence);
    }

    private static final String ENGINE_VERSION = "gtasa-android-matching@3522df15";
    private static final int SUPPORTED_MASK = 0x07; // renderer + left/right analog input paths
    private static final Object LOAD_LOCK = new Object();
    private static boolean loadAttempted;
    private static NativeRuntimeJni loadResult;

    private final boolean libraryLoaded;
    private final String loadDiagnostic;
    private final AtomicReference<NvEventQueueActivity> host = new AtomicReference<>();
    private final AtomicBoolean startConsumed = new AtomicBoolean();
    private final AtomicBoolean nativeStartAttempted = new AtomicBoolean();
    private final AtomicLong eventSequence = new AtomicLong();
    private volatile RuntimeSession activeSession;
    private volatile Callback callback;

    private NativeRuntimeJni(boolean libraryLoaded, String loadDiagnostic) {
        this.libraryLoaded = libraryLoaded;
        this.loadDiagnostic = loadDiagnostic;
    }

    static NativeRuntimeJni disabled() { return new NativeRuntimeJni(false, "native runtime is disabled"); }

    String loadDiagnostic() { return loadDiagnostic; }

    /**
     * Load the validated packaged ARM64 dependency closure exactly once. This does not initialize
     * the engine, declare gameplay ready, or enable PLAY; coordinator lifecycle events remain the
     * only readiness authority.
     */
    static NativeRuntimeJni loadAuthorized(File nativeLibraryDirectory, boolean rightsAuthorized,
                                           boolean verifiedDataReady) {
        if (!rightsAuthorized) return new NativeRuntimeJni(false, "runtime use rights are not authorized");
        if (!verifiedDataReady) return new NativeRuntimeJni(false, "verified game data is not ready");
        synchronized (LOAD_LOCK) {
            if (loadAttempted) return loadResult;
            loadAttempted = true;
            RuntimeLibraryLoadGate gate = new RuntimeLibraryLoadGate();
            RuntimeLibraryLoadGate.Outcome result = gate.load(
                    nativeLibraryDirectory == null ? null : nativeLibraryDirectory.toPath(),
                    true, true, System::loadLibrary);
            loadResult = result.librariesLoaded()
                    ? new NativeRuntimeJni(true, null)
                    : new NativeRuntimeJni(false, result.diagnostic());
            return loadResult;
        }
    }

    /** True only while a fresh one-shot engine session can be admitted. */
    boolean available() { return libraryLoaded && !startConsumed.get(); }

    /** Cleanup remains callable after the one-shot start has consumed availability. */
    boolean libraryLoaded() { return libraryLoaded; }

    void bindHost(NvEventQueueActivity activity) {
        Objects.requireNonNull(activity, "activity");
        NvEventQueueActivity existing = host.get();
        if (existing != null && existing != activity && startConsumed.get()) return;
        host.set(activity);
    }

    boolean nativeStartAttempted() { return nativeStartAttempted.get(); }

    RuntimeCapabilities capabilities() {
        requireAvailable();
        return RuntimeCapabilities.of(ENGINE_VERSION, RuntimeCapabilities.Feature.RENDERING,
                RuntimeCapabilities.Feature.MOVEMENT_INPUT, RuntimeCapabilities.Feature.CAMERA_LOOK_INPUT);
    }

    void attachSurface(RuntimeSession session, Surface surface) {
        if (!available()) throw new IllegalStateException("engine session is unavailable or already consumed");
        requireHost().attachRuntimeSurface(session, surface);
    }

    void cancelPrepared(RuntimeSession session) {
        if (nativeStartAttempted.get()) throw new IllegalStateException("native start may already own resources");
        NvEventQueueActivity activity = requireHost();
        activity.cancelPreparedRuntime(session);
        if (session.equals(activeSession)) {
            activeSession = null;
            callback = null;
        }
        startConsumed.compareAndSet(true, false);
    }

    void prepare(RuntimeSession session, Callback eventCallback) {
        requireAvailable();
        NvEventQueueActivity activity = requireHost();
        if (activeSession != null) throw new IllegalStateException("another native session is prepared");
        activeSession = Objects.requireNonNull(session, "session");
        callback = Objects.requireNonNull(eventCallback, "eventCallback");
        eventSequence.set(0);
        try {
            activity.bindRuntime(session, new NvEventQueueActivity.FirstFrameListener() {
                @Override public void onFirstFrame(long sessionId, long generation, long timestampNanos) {
                    NativeRuntimeJni.this.onFirstFrame(sessionId, generation, timestampNanos);
                }
                @Override public void onRuntimeEndedBeforeFirstFrame(long sessionId, long generation,
                                                                      long timestampNanos) {
                    RuntimeSession owner = activeSession;
                    if (owner != null && owner.sessionId() == sessionId && owner.generation() == generation)
                        emit(7, timestampNanos, 0, null, 2,
                                "native engine exited before presenting a frame", null, 0);
                }
            });
        } catch (RuntimeException failure) {
            activeSession = null;
            callback = null;
            throw failure;
        }
    }

    void initialize(RuntimeSession session) {
        requireAvailable();
        requireOwner(session);
        if (!startConsumed.compareAndSet(false, true))
            throw new IllegalStateException("engine Android event loop is one-shot in this process");
        NvEventQueueActivity activity = requireHost();
        emit(1, System.nanoTime(), 0, null, 0, "legacy engine library loaded", null, 0);
        try {
            nativeStartAttempted.set(true);
            if (!activity.startNativeRuntime(session))
                throw new IllegalStateException("legacy native engine initialization was rejected");
        } catch (RuntimeException | LinkageError failure) {
            emit(7, System.nanoTime(), 0, null, 1, "legacy native engine initialization failed", null, 0);
            throw failure;
        }
    }

    void detachSurface(RuntimeSession session) {
        requireOwner(session);
        requireHost().retireRuntimeSurface(session);
    }

    void input(RuntimeSession session, InputFrame frame) {
        requireOwner(session);
        if (frame.sprint() || frame.jump())
            throw new UnsupportedOperationException("sprint/jump mapping is not verified for this engine build");
        requireHost().submitRuntimeInput(session, frame);
    }

    void action(RuntimeSession session, RuntimeAction action) {
        requireOwner(session);
        throw new UnsupportedOperationException("discrete action results are not bridged by the legacy engine API");
    }

    void stop(RuntimeSession session) { requireHost().stopNativeRuntime(requireOwner(session)); }

    void release(RuntimeSession session) {
        RuntimeSession owner = requireOwner(session);
        requireHost().releaseNativeRuntime(owner);
        callback = null;
        activeSession = null;
    }

    private void onFirstFrame(long sessionId, long generation, long timestampNanos) {
        RuntimeSession owner = activeSession;
        if (owner == null || owner.sessionId() != sessionId || owner.generation() != generation) return;
        emit(2, timestampNanos, SUPPORTED_MASK, ENGINE_VERSION, 0, null, null, 0);
        emit(3, timestampNanos, 0, null, 0, null, null, 0);
    }

    private void emit(int type, long timestamp, int mask, String version, int error,
                      String diagnostic, String actionId, long actionSequence) {
        RuntimeSession owner = activeSession;
        Callback sink = callback;
        if (owner == null || sink == null) return;
        try {
            sink.onEvent(owner.sessionId(), owner.generation(), type, eventSequence.incrementAndGet(),
                    Math.max(0L, timestamp), mask, version, error, diagnostic, actionId, actionSequence);
        } catch (RuntimeException deliveryFailure) {
            // Never propagate a Java bridge failure through a JNI callback. The coordinator's
            // phase deadline will fail closed if it did not receive a required milestone.
            callback = null;
        }
    }

    private RuntimeSession requireOwner(RuntimeSession session) {
        RuntimeSession owner = activeSession;
        if (owner == null || !owner.equals(session)) throw new IllegalStateException("stale runtime session");
        return owner;
    }
    private NvEventQueueActivity requireHost() {
        NvEventQueueActivity value = host.get();
        if (value == null) throw new IllegalStateException("Android engine host is not attached");
        return value;
    }
    private void requireAvailable() {
        if (!libraryLoaded) throw new IllegalStateException("authorized native runtime library is unavailable");
    }
}
