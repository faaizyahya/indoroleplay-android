package id.indoroleplay.android;

import android.view.Surface;

import host.runtimebridge.InputFrame;
import host.runtimebridge.RuntimeAction;
import host.runtimebridge.RuntimeAdapter;
import host.runtimebridge.RuntimeBootstrap;
import host.runtimebridge.RuntimeCapabilities;
import host.runtimebridge.RuntimeError;
import host.runtimebridge.RuntimeEvent;
import host.runtimebridge.RuntimeRequest;
import host.runtimebridge.RuntimeSession;
import host.androidsurface.SurfaceLifetimeRegistry;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Android adapter boundary. It stays unavailable until an authorized native library is supplied. */
final class NativeRuntimeAdapter implements RuntimeAdapter {
    enum CleanupState {
        IDLE, ACTIVE, STOP_REQUESTED, DETACHING, DETACH_ACKNOWLEDGED, RELEASING,
        RELEASED, CLEANUP_FAILED_RETAINED, TIMED_OUT_RETAINED
    }

    private static final class CleanupTicket {
        final RuntimeSession session;
        final CompletableFuture<Void> completion = new CompletableFuture<>();
        CleanupTicket(RuntimeSession session) { this.session = session; }
    }

    private record Active(RuntimeSession session, RuntimeBootstrap.RuntimeEventSink sink,
                          RuntimeCapabilities supported,
                          SurfaceLifetimeRegistry.Lease<Surface> surfaceLease,
                          CleanupTicket cleanup) { }

    private final SurfaceRegistry surfaces;
    private final NativeRuntimeJni jni;
    private final AtomicReference<Active> active = new AtomicReference<>();
    private final AtomicBoolean runtimeDisabled = new AtomicBoolean();
    private volatile CleanupState cleanupState = CleanupState.IDLE;
    private final Object cleanupGate = new Object();
    private CleanupTicket cleanupTicket;

    NativeRuntimeAdapter(SurfaceRegistry surfaces, NativeRuntimeJni jni) {
        this.surfaces = Objects.requireNonNull(surfaces, "surfaces");
        this.jni = Objects.requireNonNull(jni, "jni");
    }

    boolean runtimeLibraryAvailable() { return jni.available() && !runtimeDisabled.get(); }

    void bindHost(com.nvidia.devtech.NvEventQueueActivity host) { jni.bindHost(host); }

    CleanupState cleanupState() { return cleanupState; }

    boolean hasRetainedNativeOwnership() { return active.get() != null; }

    void disableRuntime() { runtimeDisabled.set(true); }

    void markStopRequested(RuntimeSession session) {
        Active owner = active.get();
        if (owner != null && owner.session().equals(session)) cleanupState = CleanupState.STOP_REQUESTED;
    }

    void markCleanupFailed(RuntimeSession session) {
        Active owner = active.get();
        if (owner != null && owner.session().equals(session)) {
            surfaces.markCleanupFailed(owner.surfaceLease().handle());
            cleanupState = CleanupState.CLEANUP_FAILED_RETAINED;
            disableRuntime();
        }
    }

    void markTimedOut(RuntimeSession session) {
        Active owner = active.get();
        if (owner != null && owner.session().equals(session)) {
            surfaces.markTimedOut(owner.surfaceLease().handle());
            cleanupState = CleanupState.TIMED_OUT_RETAINED;
            disableRuntime();
        }
    }

    void coordinatorStopped() {
        if (active.get() == null) {
            cleanupState = CleanupState.RELEASED;
            synchronized (cleanupGate) {
                if (cleanupTicket != null) cleanupTicket.completion.complete(null);
            }
        }
    }

    CompletionStage<Void> awaitCleanup(RuntimeSession session) {
        return ticketFor(session).completion;
    }

    @Override public RuntimeCapabilities supportedCapabilities() {
        return jni.available() && !runtimeDisabled.get() && active.get() == null
                ? jni.capabilities() : RuntimeCapabilities.of("unavailable");
    }

    @Override public void start(RuntimeSession session, RuntimeRequest request, host.runtimebridge.SurfaceHandle handle,
                                RuntimeBootstrap.RuntimeEventSink sink) {
        Objects.requireNonNull(session, "session");
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(sink, "sink");
        if (!jni.available() || runtimeDisabled.get())
            throw new IllegalStateException("authorized native runtime is unavailable or disabled");
        CleanupTicket cleanup = ticketFor(session);
        RuntimeCapabilities supported = jni.capabilities();
        SurfaceLifetimeRegistry.Lease<Surface> surfaceLease = surfaces.acquire(handle);
        Surface surface = surfaceLease.resource();
        Active owner = new Active(session, sink, supported, surfaceLease, cleanup);
        if (!active.compareAndSet(null, owner)) {
            surfaceLease.close();
            throw new IllegalStateException("native session already active");
        }
        cleanupState = CleanupState.ACTIVE;
        // Keep the Surface lease after an initialization exception: the coordinator will invoke
        // stop/release, and those calls must settle before Android's destruction callback returns.
        try {
            jni.prepare(session, (sessionId, generation, type, sequence, timeNanos,
                    capabilityMask, runtimeVersion, errorCode, diagnostic, actionId, actionSequence) -> {
                if (sessionId != owner.session().sessionId() || generation != owner.session().generation()) return;
                try {
                    RuntimeEvent event = event(owner, type, sequence, timeNanos, capabilityMask,
                            runtimeVersion, errorCode, diagnostic, actionId, actionSequence);
                    if (event != null) owner.sink().onEvent(event);
                } catch (RuntimeException malformed) {
                    if (sequence > 0 && timeNanos >= 0) owner.sink().onEvent(RuntimeEvent.adapter(
                            RuntimeEvent.Type.RUNTIME_FAILED, owner.session(), sequence, timeNanos, null, null, 0,
                            RuntimeError.of(RuntimeError.Code.ADAPTER_FAILURE, false,
                                    "native callback payload was invalid")));
                }
            });
            jni.attachSurface(session, surface);
            jni.initialize(session);
        } catch (RuntimeException | LinkageError failure) {
            if (!jni.nativeStartAttempted()) {
                try { jni.cancelPrepared(session); } catch (RuntimeException cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                    surfaces.markCleanupFailed(owner.surfaceLease().handle());
                    disableRuntime();
                    cleanupState = CleanupState.CLEANUP_FAILED_RETAINED;
                    throw failure;
                }
                active.compareAndSet(owner, null);
                owner.surfaceLease().acknowledgeNativeUseResolved();
                owner.surfaceLease().close();
                cleanupState = CleanupState.IDLE;
                cleanup.completion.complete(null);
            } else {
                surfaces.markCleanupFailed(owner.surfaceLease().handle());
                disableRuntime();
                cleanupState = CleanupState.CLEANUP_FAILED_RETAINED;
            }
            throw failure;
        }
    }

    @Override public void submitInput(RuntimeSession session, InputFrame frame) {
        Active owner = requireOwner(session);
        jni.input(owner.session(), frame);
    }

    @Override public void requestAction(RuntimeSession session, RuntimeAction action) {
        Active owner = requireOwner(session);
        jni.action(owner.session(), action);
    }

    @Override public void stop(RuntimeSession session, CleanupCompletion completion) {
        RuntimeError error = null;
        Active owner = active.get();
        if (owner != null && owner.session().equals(session) && jni.libraryLoaded()) {
            cleanupState = CleanupState.DETACHING;
            try {
                jni.detachSurface(session);
            } catch (Throwable failure) {
                surfaces.markCleanupFailed(owner.surfaceLease().handle());
                disableRuntime();
                cleanupState = CleanupState.CLEANUP_FAILED_RETAINED;
                error = RuntimeError.of(RuntimeError.Code.CLEANUP_FAILURE, false, "native surface detach failed");
            }
            try {
                jni.stop(session);
                // quitAndWait() is the actual quiescence acknowledgement. Retiring the Java
                // Surface alone does not prove the native event thread stopped using EGL.
                owner.surfaceLease().acknowledgeNativeUseResolved();
                cleanupState = CleanupState.DETACH_ACKNOWLEDGED;
            } catch (Throwable failure) {
                surfaces.markCleanupFailed(owner.surfaceLease().handle());
                disableRuntime();
                cleanupState = CleanupState.CLEANUP_FAILED_RETAINED;
                if (error == null)
                    error = RuntimeError.of(RuntimeError.Code.CLEANUP_FAILURE, false, "native stop failed");
            }
        }
        completion.complete(error);
    }

    @Override public void release(RuntimeSession session, CleanupCompletion completion) {
        Active owner = active.get();
        CleanupTicket ticket = ticketFor(session);
        if (owner != null && !owner.session().equals(session)) {
            completion.complete(RuntimeError.of(RuntimeError.Code.CLEANUP_FAILURE, false,
                    "another native session still owns the adapter"));
            return;
        }
        if (owner != null && jni.libraryLoaded()) {
            cleanupState = CleanupState.RELEASING;
            try {
                jni.release(session);
            } catch (Throwable failure) {
                // Keep the native Surface wrapper and the adapter's ownership gate. An incomplete
                // native release must never look like a completed Android Surface teardown.
                surfaces.markCleanupFailed(owner.surfaceLease().handle());
                disableRuntime();
                cleanupState = CleanupState.CLEANUP_FAILED_RETAINED;
                completion.complete(RuntimeError.of(RuntimeError.Code.CLEANUP_FAILURE, false,
                        "native release incomplete; surface retained"));
                return;
            }
            owner.surfaceLease().acknowledgeNativeUseResolved();
            owner.surfaceLease().close();
            active.compareAndSet(owner, null);
            cleanupState = CleanupState.RELEASED;
        } else if (owner == null) {
            cleanupState = CleanupState.RELEASED;
        }
        ticket.completion.complete(null);
        completion.complete(null);
    }

    private Active requireOwner(RuntimeSession session) {
        Active owner = active.get();
        if (owner == null || !owner.session().equals(session))
            throw new IllegalStateException("stale native runtime session");
        return owner;
    }

    private CleanupTicket ticketFor(RuntimeSession session) {
        Objects.requireNonNull(session, "session");
        synchronized (cleanupGate) {
            if (cleanupTicket != null && cleanupTicket.session.equals(session)) return cleanupTicket;
            if (cleanupTicket != null && !cleanupTicket.completion.isDone())
                throw new IllegalStateException("previous native Surface cleanup is still pending");
            cleanupTicket = new CleanupTicket(session);
            return cleanupTicket;
        }
    }

    private RuntimeEvent event(Active owner, int type, long sequence, long timeNanos,
                               int mask, String version, int errorCode, String diagnostic,
                               String actionId, long actionSequence) {
        RuntimeEvent.Type eventType = switch (type) {
            case 1 -> RuntimeEvent.Type.RUNTIME_LOADED;
            case 2 -> RuntimeEvent.Type.INITIALIZED;
            case 3 -> RuntimeEvent.Type.FIRST_FRAME_PRESENTED;
            case 4 -> RuntimeEvent.Type.GAMEPLAY_OBSERVATION;
            case 5 -> RuntimeEvent.Type.ACTION_OBSERVED;
            case 6 -> RuntimeEvent.Type.SURFACE_LOST;
            case 7 -> RuntimeEvent.Type.RUNTIME_FAILED;
            default -> null;
        };
        if (eventType == null) return null;
        RuntimeCapabilities capabilities = eventType == RuntimeEvent.Type.INITIALIZED
                ? capabilities(mask, version, owner.supported()) : null;
        RuntimeError error = eventType == RuntimeEvent.Type.RUNTIME_FAILED
                ? RuntimeError.of(nativeError(errorCode), false, diagnostic == null ? "native failure" : diagnostic) : null;
        return RuntimeEvent.adapter(eventType, owner.session(), sequence, timeNanos, capabilities, actionId,
                actionSequence, error);
    }

    private RuntimeCapabilities capabilities(int mask, String version, RuntimeCapabilities supported) {
        // Use the preflight snapshot; never call back into JNI from a native callback thread.
        if (!supported.runtimeVersion().equals(version) || (mask & ~0x1ff) != 0)
            throw new IllegalArgumentException("invalid native capability declaration");
        java.util.EnumSet<RuntimeCapabilities.Feature> features = java.util.EnumSet.noneOf(RuntimeCapabilities.Feature.class);
        RuntimeCapabilities.Feature[] all = RuntimeCapabilities.Feature.values();
        for (int i = 0; i < all.length; i++) if ((mask & (1 << i)) != 0) features.add(all[i]);
        if (!supported.features().containsAll(features))
            throw new IllegalArgumentException("runtime declared unsupported capabilities");
        return new RuntimeCapabilities(features, version);
    }

    private RuntimeError.Code nativeError(int code) {
        return switch (code) {
            case 1 -> RuntimeError.Code.START_FAILURE;
            case 2 -> RuntimeError.Code.INITIALIZATION_FAILURE;
            case 3 -> RuntimeError.Code.SURFACE_LOST;
            case 4 -> RuntimeError.Code.FIRST_FRAME_TIMEOUT;
            default -> RuntimeError.Code.ADAPTER_FAILURE;
        };
    }
}
