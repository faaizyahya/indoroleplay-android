package host.runtimebridge;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

/** Synthetic adapter for contract validation only; it makes no gameplay claims. */
final class FakeRuntimeAdapter implements RuntimeAdapter {
    private volatile RuntimeCapabilities supported;
    private volatile RuntimeCapabilities declared;
    private volatile RuntimeSession session;
    private volatile RuntimeBootstrap.RuntimeEventSink sink;
    private volatile boolean autoCompleteCleanup = true;
    private volatile boolean throwOnStart;
    private volatile boolean throwOnInput;
    private volatile boolean throwOnAction;
    private volatile CountDownLatch startGate;
    private volatile CountDownLatch startEntered;
    private volatile CountDownLatch startObserved;
    private volatile CountDownLatch startPublished;
    private volatile CountDownLatch capabilitiesGate;
    private volatile CountDownLatch capabilitiesEntered;
    private volatile CountDownLatch stopEntered;
    private volatile CountDownLatch releaseEntered;
    private volatile CountDownLatch inputGate;
    private volatile CountDownLatch actionGate;
    private volatile CountDownLatch actionObservedLatch;
    volatile CountDownLatch releaseReturnGate;
    private volatile CountDownLatch releaseCallbackSent;
    private volatile RuntimeEvent.Type startEventType;
    private volatile long startEventTime;
    private volatile RuntimeError nextStopFailure;
    private volatile RuntimeError nextReleaseFailure;
    private volatile RuntimeAdapter.CleanupCompletion pendingStop;
    private volatile RuntimeAdapter.CleanupCompletion pendingRelease;
    private volatile RuntimeAdapter.CleanupCompletion lastStopCompletion;
    private volatile RuntimeAdapter.CleanupCompletion lastReleaseCompletion;
    private volatile Thread lastEntryThread;
    private volatile boolean failNextCapabilities;
    private volatile RuntimeEvent nextInjectedEvent;
    private volatile RuntimeError failureOnStart;
    private long eventSequence;
    private int stopCalls, releaseCalls, startCalls, inputCalls, actionCalls, capabilitiesCalls;
    private final List<Long> inputSequences = new ArrayList<>();
    private final List<Long> actionSequences = new ArrayList<>();

    FakeRuntimeAdapter(RuntimeCapabilities supported, RuntimeCapabilities declared) {
        this.supported = Objects.requireNonNull(supported);
        this.declared = Objects.requireNonNull(declared);
    }

    void setSupported(RuntimeCapabilities value) { supported = Objects.requireNonNull(value); }
    void setDeclared(RuntimeCapabilities value) { declared = Objects.requireNonNull(value); }
    void setAutoCompleteCleanup(boolean value) { autoCompleteCleanup = value; }
    void throwOnStart(boolean value) { throwOnStart = value; }
    void throwOnInput(boolean value) { throwOnInput = value; }
    void throwOnAction(boolean value) { throwOnAction = value; }
    void failNextCapabilities() { failNextCapabilities = true; }
    void failNextStop(RuntimeError error) { nextStopFailure = error; }
    void failNextRelease(RuntimeError error) { nextReleaseFailure = error; }
    void unblockAll() {
        autoCompleteCleanup = true;
        CountDownLatch a = startGate, b = capabilitiesGate, c = inputGate, d = actionGate;
        if (a != null) a.countDown(); if (b != null) b.countDown(); if (c != null) c.countDown(); if (d != null) d.countDown();
        CleanupCompletion stop = pendingStop; pendingStop = null; if (stop != null) stop.complete(null);
        CleanupCompletion release = pendingRelease; pendingRelease = null; if (release != null) release.complete(null);
    }
    void blockStart(CountDownLatch entered, CountDownLatch release) { startEntered = entered; startGate = release; }
    void observeStart(CountDownLatch entered) { startObserved = entered; }
    void observeStartPublication(CountDownLatch published) { startPublished = published; }
    void blockCapabilities(CountDownLatch entered, CountDownLatch release) { capabilitiesEntered = entered; capabilitiesGate = release; }
    void observeCleanupEntries(CountDownLatch stop, CountDownLatch release) { stopEntered = stop; releaseEntered = release; }
    void blockInput(CountDownLatch gate) { inputGate = gate; }
    void blockAction(CountDownLatch gate) { actionGate = gate; }
    void observeActionCalls(CountDownLatch latch) { actionObservedLatch = latch; }
    void observeReleaseCallback(CountDownLatch latch) { releaseCallbackSent = latch; }
    void emitDuringStart(RuntimeEvent.Type type, long timestamp) { startEventType = type; startEventTime = timestamp; }
    void injectNextEvent(RuntimeEvent event) { nextInjectedEvent = event; }
    void failOnStart(RuntimeError error) { failureOnStart = Objects.requireNonNull(error); }
    RuntimeAdapter.CleanupCompletion lastStopCompletion() { return lastStopCompletion; }
    RuntimeAdapter.CleanupCompletion lastReleaseCompletion() { return lastReleaseCompletion; }
    RuntimeBootstrap.RuntimeEventSink eventSink() { return sink; }
    RuntimeSession session() { return session; }
    synchronized int startCalls() { return startCalls; }
    synchronized int stopCalls() { return stopCalls; }
    synchronized int releaseCalls() { return releaseCalls; }
    synchronized int inputCalls() { return inputCalls; }
    synchronized int actionCalls() { return actionCalls; }
    synchronized int capabilitiesCalls() { return capabilitiesCalls; }
    synchronized List<Long> inputSequences() { return List.copyOf(inputSequences); }
    synchronized List<Long> actionSequences() { return List.copyOf(actionSequences); }
    Thread lastEntryThread() { return lastEntryThread; }

    private void entry() {
        lastEntryThread = Thread.currentThread();
        if (Thread.currentThread().getName().contains("coordinator"))
            throw new AssertionError("adapter entry on coordinator actor");
    }
    private static void await(CountDownLatch latch) throws InterruptedException {
        if (latch != null) latch.await();
    }

    @Override public RuntimeCapabilities supportedCapabilities() {
        entry();
        synchronized (this) { capabilitiesCalls++; notifyAll(); }
        if (capabilitiesEntered != null) capabilitiesEntered.countDown();
        try { await(capabilitiesGate); } catch (InterruptedException ex) { Thread.currentThread().interrupt(); throw new IllegalStateException(ex); }
        if (failNextCapabilities) { failNextCapabilities = false; throw new IllegalStateException("synthetic preflight failure"); }
        return supported;
    }

    @Override public void start(RuntimeSession session, RuntimeRequest request, SurfaceHandle surface,
                                RuntimeBootstrap.RuntimeEventSink sink) throws Exception {
        entry();
        synchronized (this) { startCalls++; notifyAll(); }
        this.session = session;
        this.sink = sink;
        CountDownLatch publication = startPublished;
        if (publication != null) publication.countDown();
        RuntimeEvent.Type first = startEventType;
        if (first != null) emit(first, startEventTime);
        RuntimeEvent injected = nextInjectedEvent;
        nextInjectedEvent = null;
        if (injected != null) sink.onEvent(injected);
        RuntimeError startFailure = failureOnStart;
        failureOnStart = null;
        if (startFailure != null) sink.onEvent(RuntimeEvent.adapter(RuntimeEvent.Type.RUNTIME_FAILED,
                session, nextSequence(), 0, null, null, 0, startFailure));
        if (startObserved != null) startObserved.countDown();
        if (throwOnStart) throw new Exception("synthetic start fault");
        if (startEntered != null) startEntered.countDown();
        await(startGate);
    }

    void emit(RuntimeEvent.Type type, long observedAtNanos) {
        RuntimeSession current = session;
        if (current == null || sink == null) return;
        RuntimeCapabilities caps = type == RuntimeEvent.Type.INITIALIZED ? declared : null;
        RuntimeError error = type == RuntimeEvent.Type.RUNTIME_FAILED
                ? RuntimeError.of(RuntimeError.Code.INITIALIZATION_FAILURE, true, "synthetic runtime failure") : null;
        sink.onEvent(RuntimeEvent.adapter(type, current, nextSequence(), observedAtNanos, caps, null, 0, error));
    }
    void emit(RuntimeEvent event) { RuntimeBootstrap.RuntimeEventSink current = sink; if (current != null) current.onEvent(event); }
    void emitActionObserved(String id, long sequence, long timestamp) {
        RuntimeSession current = session;
        if (current != null && sink != null) sink.onEvent(RuntimeEvent.adapter(RuntimeEvent.Type.ACTION_OBSERVED,
                current, nextSequence(), timestamp, null, id, sequence, null));
    }
    void emitGameplayObservation(long timestamp) {
        RuntimeSession current = session;
        if (current != null && sink != null) sink.onEvent(RuntimeEvent.adapter(RuntimeEvent.Type.GAMEPLAY_OBSERVATION,
                current, nextSequence(), timestamp, null, null, 0, null));
    }
    synchronized void awaitStartCalls(int target) { awaitCounter(() -> startCalls >= target, "adapter start"); }
    synchronized void awaitCapabilitiesCalls(int target) {
        awaitCounter(() -> capabilitiesCalls >= target, "adapter capability discovery");
    }
    synchronized void awaitActionCalls(int target) { awaitCounter(() -> actionCalls >= target, "adapter action"); }
    private void awaitCounter(java.util.function.BooleanSupplier condition, String what) {
        long end = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            long left = end - System.nanoTime();
            if (left <= 0) throw new AssertionError("timed out awaiting " + what);
            try { java.util.concurrent.TimeUnit.NANOSECONDS.timedWait(this, left); }
            catch (InterruptedException ex) { Thread.currentThread().interrupt(); throw new AssertionError(ex); }
        }
    }
    private synchronized long nextSequence() { return ++eventSequence; }

    @Override public void stop(RuntimeSession session, CleanupCompletion completion) {
        entry();
        synchronized (this) { stopCalls++; }
        lastStopCompletion = completion;
        RuntimeError failure = nextStopFailure; nextStopFailure = null;
        if (autoCompleteCleanup) completion.complete(failure); else pendingStop = completion;
        if (stopEntered != null) stopEntered.countDown();
    }
    @Override public void release(RuntimeSession session, CleanupCompletion completion) {
        entry();
        synchronized (this) { releaseCalls++; }
        lastReleaseCompletion = completion;
        RuntimeError failure = nextReleaseFailure; nextReleaseFailure = null;
        if (autoCompleteCleanup) {
            completion.complete(failure);
            if (releaseCallbackSent != null) releaseCallbackSent.countDown();
            try { await(releaseReturnGate); } catch (InterruptedException ex) { throw new IllegalStateException(ex); }
        } else pendingRelease = completion;
        if (releaseEntered != null) releaseEntered.countDown();
    }
    void completeStop(RuntimeError error) { CleanupCompletion c = pendingStop; pendingStop = null; if (c != null) c.complete(error); }
    void completeRelease(RuntimeError error) {
        CleanupCompletion c = pendingRelease; pendingRelease = null;
        if (c != null) { c.complete(error); if (releaseCallbackSent != null) releaseCallbackSent.countDown(); }
    }

    @Override public void submitInput(RuntimeSession session, InputFrame frame) throws Exception {
        entry();
        synchronized (this) { inputCalls++; inputSequences.add(frame.sequence()); }
        await(inputGate);
        if (throwOnInput) throw new Exception("synthetic input fault");
    }
    @Override public void requestAction(RuntimeSession session, RuntimeAction action) throws Exception {
        entry();
        synchronized (this) { actionCalls++; actionSequences.add(action.sequence()); notifyAll(); }
        if (actionObservedLatch != null) actionObservedLatch.countDown();
        await(actionGate);
        if (throwOnAction) throw new Exception("synthetic action fault");
    }
}
