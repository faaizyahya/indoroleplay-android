package host.runtimebridge;

import java.lang.reflect.Constructor;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import javax.tools.ToolProvider;

/** Host-only synthetic contract checks. No gameplay, Android, native runtime, or network is used. */
public final class RuntimeBridgeContractTest {
    private static final RuntimeCapabilities ALL = RuntimeCapabilities.of("fake-1",
            RuntimeCapabilities.Feature.RENDERING, RuntimeCapabilities.Feature.MOVEMENT_INPUT,
            RuntimeCapabilities.Feature.CAMERA_LOOK_INPUT, RuntimeCapabilities.Feature.SPRINT,
            RuntimeCapabilities.Feature.JUMP, RuntimeCapabilities.Feature.INTERACTION,
            RuntimeCapabilities.Feature.VEHICLE_ENTER, RuntimeCapabilities.Feature.VEHICLE_EXIT,
            RuntimeCapabilities.Feature.RESOURCE_LOADING);
    private static final SurfaceHandle SURFACE = new SurfaceHandle("synthetic-surface", 1);
    private static final List<Fixture> FIXTURES = new ArrayList<>();

    private static final class ManualTime implements RuntimeLifecycleCoordinator.MonotonicClock,
            RuntimeLifecycleCoordinator.Scheduler {
        private record Timer(long deadline, Runnable task, boolean[] canceled) { }
        private final List<Timer> timers = new ArrayList<>();
        private final List<Runnable> held = new ArrayList<>();
        private long now;
        private boolean holdDueCallbacks;
        @Override public synchronized long nowNanos() { return now; }
        @Override public synchronized RuntimeLifecycleCoordinator.Cancellable scheduleAt(long deadline, Runnable task) {
            boolean[] canceled = {false};
            timers.add(new Timer(deadline, task, canceled));
            return () -> canceled[0] = true;
        }
        synchronized void holdDueCallbacks() { holdDueCallbacks = true; }
        void releaseDueCallbacks() {
            List<Runnable> due;
            synchronized (this) {
                holdDueCallbacks = false;
                due = new ArrayList<>(held);
                held.clear();
            }
            due.forEach(Runnable::run);
        }
        void advance(long value) {
            List<Timer> due;
            synchronized (this) {
                if (value < now) throw new IllegalArgumentException("monotonic time cannot move backwards");
                now = value;
                due = timers.stream().filter(t -> !t.canceled()[0] && t.deadline() <= now)
                        .sorted(Comparator.comparingLong(Timer::deadline)).toList();
                timers.removeAll(due);
                if (holdDueCallbacks) {
                    due.forEach(timer -> held.add(timer.task()));
                    return;
                }
            }
            runDue(due);
        }
        private static void runDue(List<Timer> due) {
            due.forEach(t -> { if (!t.canceled()[0]) t.task().run(); });
        }
    }

    private static final class FaultClock implements RuntimeLifecycleCoordinator.MonotonicClock {
        private final ManualTime time;
        private final Set<Integer> failingReads = new HashSet<>();
        private int reads;
        private boolean permanentFailure;
        FaultClock(ManualTime time) { this.time = time; }
        synchronized void failAt(int read) { failingReads.add(read); }
        synchronized void failNext() { failingReads.add(reads + 1); }
        synchronized void failPermanently() { permanentFailure = true; }
        synchronized int reads() { return reads; }
        synchronized boolean failurePending() { return permanentFailure || failingReads.contains(reads + 1); }
        @Override public long nowNanos() {
            int current;
            synchronized (this) {
                current = ++reads;
                if (permanentFailure || failingReads.remove(current))
                    throw new IllegalStateException("synthetic clock failure");
            }
            return time.nowNanos();
        }
    }

    private static final class Collector {
        private final List<RuntimeEvent> events = new ArrayList<>();
        synchronized void add(RuntimeEvent event) { events.add(event); notifyAll(); }
        synchronized List<RuntimeEvent> snapshot() { return List.copyOf(events); }
        synchronized RuntimeEvent await(Predicate<RuntimeEvent> predicate) {
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (events.stream().noneMatch(predicate)) {
                long left = end - System.nanoTime();
                if (left <= 0) throw new AssertionError("timed out awaiting synthetic event");
                try { TimeUnit.NANOSECONDS.timedWait(this, left); }
                catch (InterruptedException ex) { Thread.currentThread().interrupt(); throw new AssertionError(ex); }
            }
            return events.stream().filter(predicate).findFirst().orElseThrow();
        }
        synchronized long count(Predicate<RuntimeEvent> predicate) { return events.stream().filter(predicate).count(); }
    }

    private static final class Fixture {
        final ManualTime time = new ManualTime();
        final FakeRuntimeAdapter adapter;
        final RuntimeLifecycleCoordinator bridge;
        final FaultClock injectedClock;
        final Collector events = new Collector();
        CountDownLatch startObserved = new CountDownLatch(1);
        RuntimeSession session;
        Fixture() { this(ALL, ALL, false); }
        Fixture(RuntimeCapabilities supported, RuntimeCapabilities declared) {
            this(supported, declared, false);
        }
        Fixture(boolean withFaultClock) { this(ALL, ALL, withFaultClock); }
        Fixture(RuntimeCapabilities supported, RuntimeCapabilities declared, boolean withFaultClock) {
            adapter = new FakeRuntimeAdapter(supported, declared);
            adapter.observeStart(startObserved);
            injectedClock = withFaultClock ? new FaultClock(time) : null;
            bridge = new RuntimeLifecycleCoordinator(adapter, injectedClock == null ? time : injectedClock, time);
            synchronized (FIXTURES) { FIXTURES.add(this); }
        }
        RuntimeBootstrap.StartResult start() {
            startObserved = new CountDownLatch(1);
            adapter.observeStart(startObserved);
            RuntimeBootstrap.StartResult result = bridge.start(request(), SURFACE, events::add);
            if (result.status() == RuntimeBootstrap.ResultStatus.ACCEPTED) {
                session = result.session();
                await(startObserved);
            }
            return result;
        }
        void emit(RuntimeEvent.Type type) { adapter.emit(type, time.nowNanos()); settle(); }
        void ready() {
            check(start().status() == RuntimeBootstrap.ResultStatus.ACCEPTED, "start accepted");
            emit(RuntimeEvent.Type.RUNTIME_LOADED);
            emit(RuntimeEvent.Type.INITIALIZED);
            emit(RuntimeEvent.Type.FIRST_FRAME_PRESENTED);
            check(bridge.state() == RuntimeBootstrap.State.GAMEPLAY_READY,
                    "coordinator readiness follows first frame: state=" + bridge.state() + " error=" + bridge.lastError());
            events.await(e -> e.type() == RuntimeEvent.Type.GAMEPLAY_READY);
        }
        void settle() { bridge.state(); }
        void close() {
            adapter.unblockAll();
            try { bridge.shutdownAsync().toCompletableFuture().get(5, TimeUnit.SECONDS); }
            catch (Exception ex) { throw new AssertionError("fixture shutdown did not complete", ex); }
        }
    }

    private static RuntimeRequest request() { return new RuntimeRequest(ALL.features(), "synthetic-test", 10, 20, 30); }
    private static Fixture fixture() { return new Fixture(); }
    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
    private static void await(CountDownLatch latch) {
        try { check(latch.await(5, TimeUnit.SECONDS), "latch timed out"); }
        catch (InterruptedException ex) { Thread.currentThread().interrupt(); throw new AssertionError(ex); }
    }
    private static void join(Thread thread) {
        try { thread.join(5000); } catch (InterruptedException ex) { Thread.currentThread().interrupt(); throw new AssertionError(ex); }
        check(!thread.isAlive(), "test thread failed to finish");
    }
    private static void actionObserved(Fixture f, long sequence) {
        f.adapter.emitActionObserved("act-" + f.session.generation() + "-" + sequence, sequence, f.time.nowNanos());
        f.settle();
    }
    private static void closeFixtures() {
        List<Fixture> closing;
        synchronized (FIXTURES) { closing = new ArrayList<>(FIXTURES); FIXTURES.clear(); }
        for (Fixture f : closing) f.close();
    }

    private static void b01PreflightUsesAdapterWorker() {
        Fixture f = fixture();
        check(f.start().status() == RuntimeBootstrap.ResultStatus.ACCEPTED, "preflight succeeds");
        check(f.adapter.capabilitiesCalls() == 1 && !f.adapter.lastEntryThread().getName().contains("coordinator"),
                "preflight runs on adapter worker");
        check(f.session != null, "session allocated after preflight");
    }
    private static void b02StartupDeadlineIsPhaseSpecific() {
        Fixture f = fixture(); f.start(); f.time.advance(11); f.settle();
        check(f.bridge.lastTerminalOutcomeForTest() == RuntimeBootstrap.State.TIMED_OUT
                && f.bridge.lastError().code() == RuntimeError.Code.STARTUP_TIMEOUT, "startup deadline owns timeout");
    }
    private static void b03CancelDuringStartWaitsForReturn() {
        Fixture f = fixture(); CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        CountDownLatch stop = new CountDownLatch(1); f.adapter.blockStart(entered, release); f.adapter.observeCleanupEntries(stop, new CountDownLatch(1));
        f.start(); await(entered); f.bridge.cancel(f.session); f.settle();
        check(f.bridge.state() == RuntimeBootstrap.State.STOPPING && f.adapter.stopCalls() == 0, "cleanup waits for active start");
        release.countDown(); await(stop); f.settle();
    }
    private static void b04PreflightRejectsUnsupportedRequest() {
        Fixture f = new Fixture(RuntimeCapabilities.of("limited", RuntimeCapabilities.Feature.RENDERING), ALL);
        RuntimeBootstrap.StartResult result = f.start();
        check(result.status() == RuntimeBootstrap.ResultStatus.REJECTED
                && result.error().code() == RuntimeError.Code.UNSUPPORTED_CAPABILITY, "unsupported request rejected pre-allocation");
        check(f.session == null, "no session allocated");
    }
    private static void b05CoordinatorOwnsReadiness() {
        Fixture f = fixture(); f.start(); f.emit(RuntimeEvent.Type.RUNTIME_LOADED); f.emit(RuntimeEvent.Type.INITIALIZED);
        check(f.bridge.state() == RuntimeBootstrap.State.INITIALIZED, "initialized is not ready");
        f.emit(RuntimeEvent.Type.FIRST_FRAME_PRESENTED);
        check(f.bridge.state() == RuntimeBootstrap.State.GAMEPLAY_READY, "coordinator determines readiness");
    }
    private static void b06ReleaseFollowsStopFailure() {
        Fixture f = fixture(); f.adapter.failNextStop(RuntimeError.of(RuntimeError.Code.CLEANUP_FAILURE, false, "synthetic stop failure"));
        f.start(); f.bridge.stop(f.session);
        f.events.await(e -> e.state() == RuntimeBootstrap.State.STOPPED);
        check(f.adapter.stopCalls() == 1 && f.adapter.releaseCalls() == 1, "release follows one failed stop");
        check(f.bridge.cleanupErrorForTest() != null, "cleanup failure retained separately");
    }
    private static void b07RuntimeCapabilityDenialFailsSession() {
        Fixture f = new Fixture(ALL, RuntimeCapabilities.of("runtime-1", RuntimeCapabilities.Feature.RENDERING));
        f.start(); f.emit(RuntimeEvent.Type.RUNTIME_LOADED); f.emit(RuntimeEvent.Type.INITIALIZED);
        f.events.await(e -> e.state() == RuntimeBootstrap.State.FAILED);
        check(f.bridge.lastError().code() == RuntimeError.Code.CAPABILITY_DENIED, "runtime declaration fails active session");
    }
    private static void b08LateCallbackCannotReviveTerminalSession() {
        Fixture f = fixture(); f.start(); RuntimeSession old = f.session; var saved = f.adapter.eventSink();
        f.bridge.cancel(old); f.events.await(e -> e.state() == RuntimeBootstrap.State.CANCELLED);
        saved.onEvent(RuntimeEvent.adapter(RuntimeEvent.Type.RUNTIME_LOADED, old, 1, 1, null, null, 0, null)); f.settle();
        check(f.bridge.state() == RuntimeBootstrap.State.APP_READY && f.adapter.stopCalls() == 1, "late event cannot revive terminal state");
    }
    private static void b09RecoveryUsesHigherGeneration() {
        Fixture f = fixture(); f.start(); RuntimeSession old = f.session; f.bridge.cancel(old);
        f.events.await(e -> e.state() == RuntimeBootstrap.State.CANCELLED);
        RuntimeBootstrap.StartResult next = f.start();
        check(next.session().generation() > old.generation(), "recovery generation increases");
    }
    private static void b10FirstFrameBeforeInitFails() {
        Fixture f = fixture(); f.start(); f.emit(RuntimeEvent.Type.FIRST_FRAME_PRESENTED);
        f.events.await(e -> e.state() == RuntimeBootstrap.State.FAILED);
        check(f.bridge.lastError().code() == RuntimeError.Code.INVALID_EVENT_ORDER, "out-of-order frame rejected");
    }
    private static void b11InputSequenceAndAxisValidation() {
        Fixture f = fixture(); f.ready();
        InputFrame one = new InputFrame(f.session, 1, 0, .5, 0, 0, 0, false, false);
        check(f.bridge.submitInput(f.session, one).status() == RuntimeBootstrap.CommandStatus.ACCEPTED, "input accepted");
        check(f.bridge.submitInput(f.session, one).error().code() == RuntimeError.Code.INVALID_COMMAND_SEQUENCE, "duplicate sequence rejected");
        boolean rejected = false;
        try { new InputFrame(f.session, 3, 0, Double.NaN, 0, 0, 0, false, false); }
        catch (IllegalArgumentException ex) { rejected = true; }
        check(rejected, "non-finite axis rejected");
    }
    private static void b12ActionAcceptanceIsNotObservation() {
        Fixture f = fixture(); f.ready();
        RuntimeAction action = new RuntimeAction.Interact("act-" + f.session.generation() + "-1", f.session, 1);
        check(f.bridge.requestAction(f.session, action).status() == RuntimeBootstrap.CommandStatus.ACCEPTED, "action request accepted");
        f.settle();
        check(f.events.count(e -> e.type() == RuntimeEvent.Type.ACTION_OBSERVED) == 0, "acceptance is not observation");
        actionObserved(f, 1);
        f.events.await(e -> e.type() == RuntimeEvent.Type.ACTION_OBSERVED);
        for (boolean fault : List.of(false, true)) {
            if (fault) f.ready();
            long seq = fault ? 1 : 2;
            f.adapter.throwOnAction(fault);
            var pending = new RuntimeAction.Interact("act-" + f.session.generation() + "-" + seq, f.session, seq);
            check(f.bridge.requestAction(f.session, pending).status() == RuntimeBootstrap.CommandStatus.ACCEPTED, "reserved result");
            if (!fault) f.bridge.cancel(f.session);
            f.events.await(e -> e.type() == RuntimeEvent.Type.ACTION_CANCELLED && e.session().equals(pending.session())
                    && e.actionSequence() == seq);
            f.events.await(e -> e.session().equals(pending.session()) && e.state() ==
                    (fault ? RuntimeBootstrap.State.FAILED : RuntimeBootstrap.State.CANCELLED));
        }
    }
    private static void b13FakeDoesNotClaimGameplay() {
        for (RuntimeEvent.Type type : RuntimeEvent.Type.values())
            check(!type.name().contains("PHYSICS") && !type.name().contains("RENDERED")
                    && !type.name().contains("VEHICLE_OCCUPIED"), "no simulated gameplay event exists");
        check(java.util.Arrays.stream(FakeRuntimeAdapter.class.getDeclaredMethods()).noneMatch(m -> m.getName().contains("physics")
                || m.getName().contains("render") || m.getName().contains("drive")), "fake contains no gameplay method");
    }
    private static void b14DuplicateStartDoesNotAllocateSession() {
        Fixture f = fixture(); RuntimeSession first = f.start().session();
        RuntimeBootstrap.StartResult duplicate = f.start();
        check(duplicate.status() == RuntimeBootstrap.ResultStatus.REJECTED
                && duplicate.error().code() == RuntimeError.Code.SESSION_BUSY
                && f.bridge.currentSession().equals(first), "duplicate start keeps original lease");
    }
    private static void b15LeaseHeldUntilReleaseCallback() {
        Fixture f = fixture(); f.adapter.setAutoCompleteCleanup(false); f.start();
        CountDownLatch stopEntered = new CountDownLatch(1), releaseEntered = new CountDownLatch(1);
        f.adapter.observeCleanupEntries(stopEntered, releaseEntered);
        f.bridge.stop(f.session); await(stopEntered);
        RuntimeAdapter.CleanupCompletion stopCallback = f.adapter.lastStopCompletion();
        check(stopCallback != null, "stop callback captured");
        stopCallback.complete(null); await(releaseEntered); f.settle();
        RuntimeAdapter.CleanupCompletion releaseCallback = f.adapter.lastReleaseCompletion();
        check(releaseCallback != null && f.bridge.currentSession() != null, "lease retained while release is pending");
        check(f.bridge.start(request(), SURFACE, f.events::add).error().code() == RuntimeError.Code.SESSION_BUSY,
                "new start rejected before release completion");
        releaseCallback.complete(null); f.events.await(e -> e.state() == RuntimeBootstrap.State.STOPPED);
    }
    private static void b16DuplicateCleanupCompletionIsIdempotent() {
        Fixture f = fixture(); f.adapter.setAutoCompleteCleanup(false); f.start();
        CountDownLatch stopEntered = new CountDownLatch(1), releaseEntered = new CountDownLatch(1);
        f.adapter.observeCleanupEntries(stopEntered, releaseEntered); f.bridge.cancel(f.session); await(stopEntered);
        RuntimeAdapter.CleanupCompletion stop = f.adapter.lastStopCompletion();
        check(stop != null, "stop invoked"); stop.complete(null); stop.complete(null); f.settle();
        await(releaseEntered); RuntimeAdapter.CleanupCompletion release = f.adapter.lastReleaseCompletion();
        check(release != null, "release follows stop"); release.complete(null); release.complete(null);
        f.events.await(e -> e.state() == RuntimeBootstrap.State.CANCELLED);
        check(f.adapter.stopCalls() == 1 && f.adapter.releaseCalls() == 1, "duplicates do not repeat cleanup");
    }
    private static void b17ManualDeadlineUsesInjectedClock() {
        Fixture f = fixture(); f.start(); f.time.advance(9); f.settle();
        check(f.bridge.state() == RuntimeBootstrap.State.STARTING, "before deadline remains starting");
        f.time.advance(10); f.settle();
        check(f.bridge.state() == RuntimeBootstrap.State.STARTING, "inclusive boundary remains valid");
        f.time.advance(11); f.events.await(e -> e.state() == RuntimeBootstrap.State.TIMED_OUT);
        check(f.bridge.lastError().code() == RuntimeError.Code.STARTUP_TIMEOUT, "timeout follows inclusive boundary");
    }
    private static void b18SurfaceLossIsTerminal() {
        Fixture f = fixture(); f.ready(); f.adapter.emit(RuntimeEvent.Type.SURFACE_LOST, 1); f.settle();
        f.events.await(e -> e.state() == RuntimeBootstrap.State.FAILED);
        check(f.bridge.lastError().code() == RuntimeError.Code.SURFACE_LOST, "surface loss has stable failure code");
    }
    private static void n01ActorAndAdapterWorkerAreSeparated() {
        Fixture f = fixture(); CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        f.adapter.blockStart(entered, release);
        AtomicReference<RuntimeBootstrap.StartResult> result = new AtomicReference<>();
        Thread caller = new Thread(() -> result.set(f.start()), "synthetic-caller");
        caller.start(); await(entered); join(caller);
        check(f.adapter.lastEntryThread().getName().contains("adapter")
                && !f.adapter.lastEntryThread().getName().contains("coordinator"), "every entry is on adapter worker");
        f.bridge.cancel(f.session); f.settle();
        check(f.bridge.state() == RuntimeBootstrap.State.STOPPING && f.adapter.stopCalls() == 0,
                "actor processes cancellation while adapter start is blocked without concurrent cleanup");
        release.countDown(); join(caller);
        f.events.await(e -> e.state() == RuntimeBootstrap.State.CANCELLED);
        check(f.adapter.stopCalls() == 1 && f.adapter.releaseCalls() == 1, "cleanup resumes only after invocation returns");
        f.close();

        Fixture claim = fixture();
        CountDownLatch claimed = new CountDownLatch(1), enter = new CountDownLatch(1);
        claim.bridge.afterClaimForTest = () -> { claimed.countDown(); await(enter); };
        RuntimeSession lease = claim.bridge.start(request(), SURFACE, claim.events::add).session();
        await(claimed);
        claim.bridge.cancel(lease);
        check(lease.equals(claim.bridge.currentSession()) && claim.adapter.startCalls() == 0
                && claim.bridge.state() == RuntimeBootstrap.State.STOPPING, "claimed start retains lease before method entry");
        enter.countDown();
        claim.events.await(e -> e.state() == RuntimeBootstrap.State.CANCELLED);
        check(claim.adapter.stopCalls() == 1 && claim.adapter.releaseCalls() == 1, "claimed start cleaned once");
        claim.close();
        Fixture deadline = fixture(); CountDownLatch startEntered = new CountDownLatch(1), startRelease = new CountDownLatch(1);
        deadline.adapter.blockStart(startEntered, startRelease); deadline.start(); await(startEntered);
        deadline.time.advance(10); deadline.settle();
        check(deadline.bridge.state() == RuntimeBootstrap.State.STARTING,
                "deadline equality does not time out while adapter start is blocked");
        deadline.time.advance(11); deadline.settle();
        check(deadline.bridge.state() == RuntimeBootstrap.State.STOPPING
                && deadline.bridge.lastError().code() == RuntimeError.Code.STARTUP_TIMEOUT
                && deadline.adapter.stopCalls() == 0, "deadline is processed while start remains blocked without overlapping cleanup");
        startRelease.countDown(); deadline.events.await(e -> e.state() == RuntimeBootstrap.State.TIMED_OUT);
    }
    private static void n02InlineAndAsyncCallbacksReturnThroughActor() throws Exception {
        Fixture f = fixture(); f.adapter.emitDuringStart(RuntimeEvent.Type.RUNTIME_LOADED, 0); f.start();
        f.settle();
        check(f.bridge.state() == RuntimeBootstrap.State.RUNTIME_LOADED, "inline callback serialized after start command");
        Thread callback = new Thread(() -> f.adapter.emit(RuntimeEvent.Type.INITIALIZED, 0));
        callback.start(); join(callback); f.settle();
        check(f.bridge.state() == RuntimeBootstrap.State.INITIALIZED, "foreign callback returned through actor");
        f.close();
        Fixture reordered = fixture(); reordered.start();
        RuntimeBootstrap.RuntimeEventSink target = reordered.adapter.eventSink();
        target.onEvent(RuntimeEvent.adapter(RuntimeEvent.Type.FIRST_FRAME_PRESENTED, reordered.session, 4, 0, null, null, 0, null));
        target.onEvent(RuntimeEvent.adapter(RuntimeEvent.Type.GAMEPLAY_OBSERVATION, reordered.session, 2, 0, null, null, 0, null));
        target.onEvent(RuntimeEvent.adapter(RuntimeEvent.Type.INITIALIZED, reordered.session, 3, 0, ALL, null, 0, null));
        reordered.settle();
        check(reordered.bridge.state() == RuntimeBootstrap.State.STARTING, "future milestones wait in bounded reorder buffer");
        target.onEvent(RuntimeEvent.adapter(RuntimeEvent.Type.RUNTIME_LOADED, reordered.session, 1, 0, null, null, 0, null));
        reordered.settle();
        check(reordered.bridge.state() == RuntimeBootstrap.State.GAMEPLAY_READY, "out-of-order arrivals emit valid milestone order");
    }
    private static void n03StaleGenerationCallbackRejected() {
        Fixture f = fixture(); f.start(); RuntimeSession old = f.session; var oldSink = f.adapter.eventSink();
        f.bridge.cancel(old); f.events.await(e -> e.state() == RuntimeBootstrap.State.CANCELLED);
        RuntimeSession next = f.start().session();
        oldSink.onEvent(RuntimeEvent.adapter(RuntimeEvent.Type.RUNTIME_LOADED, old, 88, 0, null, null, 0, null));
        oldSink.onEvent(RuntimeEvent.adapter(RuntimeEvent.Type.RUNTIME_LOADED, next, 1, 0, null, null, 0, null));
        f.settle();
        check(f.bridge.currentSession().equals(next) && f.bridge.state() == RuntimeBootstrap.State.STARTING,
                "stale callback cannot change next generation");
        check(f.bridge.staleCallbackCount() == 2, "origin-bound callback rejects old and forged current identities");
        f.adapter.emit(RuntimeEvent.Type.RUNTIME_LOADED, 0); f.settle();
        check(f.bridge.state() == RuntimeBootstrap.State.RUNTIME_LOADED,
                "rejected old callback did not consume current generation sequence");
    }
    private static void n04StopInvalidatesQueuedInput() {
        Fixture f = fixture(); f.ready();
        CountDownLatch gate = new CountDownLatch(1), entered = new CountDownLatch(1);
        f.adapter.blockAction(gate);
        f.adapter.observeActionCalls(entered);
        f.bridge.requestAction(f.session, new RuntimeAction.Interact("act-1-1", f.session, 1));
        await(entered);
        check(f.bridge.submitInput(f.session, new InputFrame(f.session, 1, 0, 1, 0, 0, 0, false, false)).status()
                == RuntimeBootstrap.CommandStatus.ACCEPTED, "queued input accepted");
        f.bridge.stop(f.session); f.settle();
        gate.countDown();
        f.events.await(e -> e.state() == RuntimeBootstrap.State.STOPPED);
        check(f.adapter.inputCalls() == 0, "queued input invalidated before dispatch");
    }
    private static void n05CapabilityDeclarationMustBeSubset() {
        RuntimeCapabilities limited = RuntimeCapabilities.of("limited", RuntimeCapabilities.Feature.RENDERING);
        Fixture f = new Fixture(limited, ALL);
        RuntimeRequest req = new RuntimeRequest(limited.features(), "limited", 10, 20, 30);
        f.session = f.bridge.start(req, SURFACE, f.events::add).session();
        await(f.startObserved);
        f.emit(RuntimeEvent.Type.RUNTIME_LOADED); f.emit(RuntimeEvent.Type.INITIALIZED);
        f.events.await(e -> e.state() == RuntimeBootstrap.State.FAILED);
        check(f.bridge.lastError().code() == RuntimeError.Code.CAPABILITY_DENIED, "over-declared/missing required features fail");
    }
    private static void n06LifecycleTimestampRegressionFails() {
        Fixture f = fixture(); f.start();
        f.adapter.emit(RuntimeEvent.adapter(RuntimeEvent.Type.RUNTIME_LOADED, f.session, 1, 5, null, null, 0, null)); f.settle();
        f.adapter.emit(RuntimeEvent.adapter(RuntimeEvent.Type.INITIALIZED, f.session, 2, 4, ALL, null, 0, null)); f.settle();
        f.events.await(e -> e.state() == RuntimeBootstrap.State.FAILED);
        check(f.bridge.lastError().code() == RuntimeError.Code.INVALID_EVENT_ORDER, "decreasing lifecycle time rejected");
    }
    private static void n07CommandSequenceAndTimestampValidation() {
        Fixture f = fixture(); f.ready();
        check(f.bridge.submitInput(f.session, new InputFrame(f.session, 1, 5, 0, 0, 0, 0, false, false)).status()
                == RuntimeBootstrap.CommandStatus.ACCEPTED, "first command accepted");
        check(f.bridge.submitInput(f.session, new InputFrame(f.session, 2, 4, 0, 0, 0, 0, false, false)).error().code()
                == RuntimeError.Code.INVALID_INPUT, "regressed command time rejected");
    }
    private static void n08ActionIdentifierIsCoordinatorIssued() {
        Fixture f = fixture(); f.ready();
        RuntimeAction bad = new RuntimeAction.Interact("secret-token-123", f.session, 1);
        check(f.bridge.requestAction(f.session, bad).status() == RuntimeBootstrap.CommandStatus.REJECTED,
                "caller-chosen sensitive action identifier rejected");
        RuntimeAction good = new RuntimeAction.Interact("act-" + f.session.generation() + "-1", f.session, 1);
        f.bridge.requestAction(f.session, good); actionObserved(f, 1);
        f.events.await(e -> e.type() == RuntimeEvent.Type.ACTION_OBSERVED);
        f.adapter.emitActionObserved("unknown-id", 17, 0);
        f.events.await(e -> e.state() == RuntimeBootstrap.State.FAILED);
        check(f.events.snapshot().stream().filter(e -> e.type() == RuntimeEvent.Type.ACTION_OBSERVED)
                .allMatch(e -> e.actionId().equals(good.actionId())), "only correlated token reaches sink");
    }
    private static void n09SchedulerNullHandleFailsClosed() {
        RuntimeLifecycleCoordinator[] bridges = new RuntimeLifecycleCoordinator[3];
        FakeRuntimeAdapter nullAdapter = new FakeRuntimeAdapter(ALL, ALL);
        bridges[0] = new RuntimeLifecycleCoordinator(nullAdapter, () -> 0, (deadline, task) -> null);
        RuntimeBootstrap.StartResult nullResult = bridges[0].start(request(), SURFACE, event -> { });
        check(nullResult.status() == RuntimeBootstrap.ResultStatus.REJECTED
                && bridges[0].state() == RuntimeBootstrap.State.APP_READY, "null scheduler handle fails before active startup");
        shutdown(bridges[0]);

        FakeRuntimeAdapter throwingAdapter = new FakeRuntimeAdapter(ALL, ALL);
        bridges[1] = new RuntimeLifecycleCoordinator(throwingAdapter, () -> 0, (deadline, task) -> {
            throw new IllegalStateException("synthetic scheduler failure");
        });
        RuntimeBootstrap.StartResult throwingResult = bridges[1].start(request(), SURFACE, event -> { });
        check(throwingResult.status() == RuntimeBootstrap.ResultStatus.REJECTED
                && bridges[1].state() == RuntimeBootstrap.State.APP_READY, "scheduler exception cannot strand a session");
        shutdown(bridges[1]);

        FakeRuntimeAdapter inlineAdapter = new FakeRuntimeAdapter(ALL, ALL);
        Collector inlineEvents = new Collector();
        bridges[2] = new RuntimeLifecycleCoordinator(inlineAdapter, () -> 0, (deadline, task) -> {
            bridges[2].fillControlForTest();
            task.run();
            return () -> { };
        });
        bridges[2].start(request(), SURFACE, inlineEvents::add);
        inlineEvents.await(e -> e.state() == RuntimeBootstrap.State.FAILED);
        check(bridges[2].lastError().code() == RuntimeError.Code.ADAPTER_FAILURE,
                "inline early timer callback is serialized and fails closed");
        shutdown(bridges[2]);
    }
    private static void shutdown(RuntimeLifecycleCoordinator bridge) {
        try { bridge.shutdownAsync().toCompletableFuture().get(5, TimeUnit.SECONDS); }
        catch (Exception ex) { throw new AssertionError("synthetic coordinator shutdown failed", ex); }
    }
    private static void n10EveryExternalStringIsSanitized() {
        RuntimeError error = RuntimeError.of(RuntimeError.Code.ADAPTER_FAILURE, true,
                "token=abc /Users/alice/private 0x1234abcd\npassword:secret");
        check(!error.diagnostic().contains("abc") && !error.diagnostic().contains("/Users/alice")
                && !error.diagnostic().contains("secret") && !error.diagnostic().contains("1234abcd"),
                "diagnostic secrets redacted");
        RuntimeCapabilities caps = RuntimeCapabilities.of("  fake-1.2+build  ", RuntimeCapabilities.Feature.RENDERING);
        check(caps.runtimeVersion().equals("fake-1.2+build"), "harmless version normalized");
        check(!RuntimeError.of(RuntimeError.Code.ADAPTER_FAILURE, true, "Authorization: Bearer synthetic-value")
                .diagnostic().contains("synthetic-value"), "entire bearer credential removed");
        for (String invalid : List.of("0x1234abcd", "v1\n2", "token-alpha", "/tmp/t", "v".repeat(100))) {
            try { RuntimeCapabilities.of(invalid); throw new AssertionError("unsafe version"); }
            catch (IllegalArgumentException expected) { }
        }
        try {
            RuntimeEvent.adapter(RuntimeEvent.Type.GAMEPLAY_OBSERVATION, new RuntimeSession(1,1), 1, 0,
                    ALL, "act-1-1", 1, error);
            throw new AssertionError("surplus payload accepted");
        } catch (IllegalArgumentException expected) { }
        boolean pathRejected = false, controlRejected = false;
        try { RuntimeCapabilities.of("/tmp/runtime", RuntimeCapabilities.Feature.RENDERING); }
        catch (IllegalArgumentException ex) { pathRejected = true; }
        try { RuntimeEvent.adapter(RuntimeEvent.Type.ACTION_OBSERVED, new RuntimeSession(1, 1), 1, 0,
                null, "token=abc", 1, null); }
        catch (IllegalArgumentException ex) { controlRejected = true; }
        check(pathRejected && controlRejected, "unsafe identity payload rejected");

        Fixture f = fixture();
        String raw = "Authorization: Bearer synthetic-bearer password=synthetic-password";
        f.adapter.failOnStart(RuntimeError.of(RuntimeError.Code.INITIALIZATION_FAILURE, true, raw));
        f.start();
        RuntimeEvent delivered = f.events.await(e -> e.state() == RuntimeBootstrap.State.FAILED && e.error() != null);
        check(!delivered.error().diagnostic().contains("synthetic-bearer")
                        && !delivered.error().diagnostic().contains("synthetic-password")
                        && delivered.error().diagnostic().equals("Runtime diagnostic redacted"),
                "sink receives fixed redaction for bearer and password credentials");
        f.close();
    }
    private static void n11ExternalPackageCanUsePublicApi() throws Exception {
        var compiler = ToolProvider.getSystemJavaCompiler();
        check(compiler != null, "JDK compiler available");
        Path dir = Files.createTempDirectory("runtimebridge-api-");
        try {
            Path source = dir.resolve("external/Client.java"); Files.createDirectories(source.getParent());
            Files.writeString(source, "package external; public final class Client { "
                    + "public long stale(host.runtimebridge.RuntimeLifecycleCoordinator c){return c.staleCallbackCount();} public static host.runtimebridge.RuntimeBootstrap create(host.runtimebridge.RuntimeAdapter a, "
                    + "host.runtimebridge.RuntimeLifecycleCoordinator.MonotonicClock c, "
                    + "host.runtimebridge.RuntimeLifecycleCoordinator.Scheduler s) { "
                    + "return new host.runtimebridge.RuntimeLifecycleCoordinator(a,c,s); } }");
            int rc = compiler.run(null, null, null, "--release", "17", "-classpath",
                    System.getProperty("java.class.path"), "-d", dir.toString(), source.toString());
            check(RuntimeLifecycleCoordinator.class.getDeclaredConstructor(RuntimeAdapter.class,
                    RuntimeLifecycleCoordinator.MonotonicClock.class, RuntimeLifecycleCoordinator.Scheduler.class,
                    java.util.concurrent.Executor.class) != null, "same-package constructor available");
            check(rc == 0, "independent package compiles");
            for (Class<?> type : List.of(RuntimeAdapter.class, RuntimeLifecycleCoordinator.class, RuntimeBootstrap.class,
                    RuntimeError.class, RuntimeEvent.class, RuntimeCapabilities.class, RuntimeSession.class,
                    RuntimeRequest.class, InputFrame.class, RuntimeAction.class, SurfaceHandle.class)) {
                if (!Modifier.isPublic(type.getModifiers())) continue;
                for (Constructor<?> c : type.getConstructors()) checkAccessible(c.getGenericParameterTypes());
                for (Method m : type.getMethods()) {
                    checkAccessible(m.getGenericParameterTypes()); checkAccessible(new Type[]{m.getGenericReturnType()});
                    checkAccessible(m.getGenericExceptionTypes());
                }
            }
        } finally {
            try (var walk = Files.walk(dir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(path -> { try { Files.deleteIfExists(path); } catch (Exception ignored) { } });
            }
        }
    }
    private static void checkAccessible(Type[] types) {
        for (Type t : types) {
            if (t instanceof Class<?> c) {
                if (c.isArray()) checkAccessible(new Type[]{c.getComponentType()});
                else if (!c.isPrimitive()) check(Modifier.isPublic(c.getModifiers()), "public API leaks inaccessible " + c.getName());
            } else if (t instanceof ParameterizedType p) {
                checkAccessible(new Type[]{p.getRawType()}); checkAccessible(p.getActualTypeArguments());
            } else if (t instanceof GenericArrayType a) checkAccessible(new Type[]{a.getGenericComponentType()});
        }
    }
    private static void n12BlockedSinkPreservesMilestones() {
        Fixture f = fixture(); CountDownLatch entered = new CountDownLatch(1), unblock = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean firstDelivery = new java.util.concurrent.atomic.AtomicBoolean();
        RuntimeBootstrap.RuntimeEventSink blockedSink = event -> {
            if (firstDelivery.compareAndSet(false, true)) { entered.countDown(); await(unblock); }
            f.events.add(event);
        };
        RuntimeBootstrap.StartResult result = f.bridge.start(request(), SURFACE, blockedSink);
        f.session = result.session(); await(f.startObserved); await(entered); f.adapter.awaitStartCalls(1);
        RuntimeBootstrap.RuntimeEventSink firstSink = f.adapter.eventSink();
        f.adapter.emit(RuntimeEvent.Type.RUNTIME_LOADED, 0);
        f.adapter.emit(RuntimeEvent.Type.INITIALIZED, 0);
        f.adapter.emit(RuntimeEvent.Type.FIRST_FRAME_PRESENTED, 0);
        f.bridge.state();
        CountDownLatch releaseSent = new CountDownLatch(1); f.bridge.sessionReleasedForTest = releaseSent::countDown;
        f.bridge.cancel(f.session);
        await(releaseSent); f.bridge.currentSession();
        check(f.bridge.lifecycleReservationsForTest() == 4, "first session retains its undelivered lifecycle reservations");

        CountDownLatch secondPublished = new CountDownLatch(1);
        f.adapter.observeStartPublication(secondPublished);
        RuntimeBootstrap.StartResult second = f.bridge.start(request(), SURFACE, blockedSink);
        f.session = second.session(); await(secondPublished);
        check(f.adapter.session().equals(second.session()) && f.adapter.eventSink() != firstSink,
                "publication signal follows second session and callback sink visibility");
        f.adapter.awaitStartCalls(2);
        f.adapter.emit(RuntimeEvent.Type.RUNTIME_LOADED, 0);
        f.adapter.emit(RuntimeEvent.Type.INITIALIZED, 0);
        f.adapter.emit(RuntimeEvent.Type.FIRST_FRAME_PRESENTED, 0);
        for (long seq = 1; seq <= 32; seq++) {
            RuntimeAction action = new RuntimeAction.Interact("act-" + f.session.generation() + "-" + seq,
                    f.session, seq);
            check(f.bridge.requestAction(f.session, action).status() == RuntimeBootstrap.CommandStatus.ACCEPTED,
                    "bounded action result reservation accepted");
        }
        f.adapter.awaitActionCalls(32);
        for (long seq = 1; seq <= 32; seq++) f.adapter.emitActionObserved(
                "act-" + f.session.generation() + "-" + seq, seq, 0);
        for (int i = 0; i < 8; i++) f.adapter.emitGameplayObservation(0);
        f.bridge.state();
        check(f.bridge.lifecycleReservationsForTest() == 8 && f.bridge.outboxSizeForTest() == 47,
                "blocked sink retains bounded milestones, action results and optional slots");
        check(f.bridge.optionalDropCountForTest() > 0, "optional overflow/coalescing is observable");
        RuntimeAction overflow = new RuntimeAction.Interact("act-" + f.session.generation() + "-33", f.session, 33);
        check(f.bridge.requestAction(f.session, overflow).status() == RuntimeBootstrap.CommandStatus.REJECTED,
                "actions backpressure when all result reservations are owned");

        releaseSent = new CountDownLatch(1); f.bridge.sessionReleasedForTest = releaseSent::countDown;
        f.bridge.stop(f.session);
        await(releaseSent); f.bridge.currentSession();
        check(f.bridge.outboxSizeForTest() == 48, "terminal event uses its reserved slot at the bounded outbox limit");
        CountDownLatch drained = new CountDownLatch(1); f.bridge.outboxDrainedForTest = drained::countDown;
        unblock.countDown(); await(drained);
        f.events.await(e -> e.state() == RuntimeBootstrap.State.STOPPED);
        check(f.bridge.lifecycleReservationsForTest() == 0, "reservations release only after successful ordered delivery");
    }
    private static void n13RetryDispositionIsStable() {
        check(RuntimeError.of(RuntimeError.Code.INVALID_REQUEST, true, "x").retryDisposition()
                == RuntimeError.RetryDisposition.NEVER, "invalid request never retries");
        check(RuntimeError.of(RuntimeError.Code.SESSION_BUSY, false, "x").retryDisposition()
                == RuntimeError.RetryDisposition.AFTER_RECOVERY, "busy retries after recovery");
        check(RuntimeError.of(RuntimeError.Code.ADAPTER_FAILURE, false, "x").retryDisposition()
                == RuntimeError.RetryDisposition.WITH_BACKOFF, "adapter failure uses backoff");
        check(RuntimeError.of(RuntimeError.Code.CLEANUP_FAILURE, true, "x").retryDisposition()
                == RuntimeError.RetryDisposition.CLEANUP_FAILURE, "cleanup failure has separate disposition");
    }
    private static void n14DeadlineBoundaryIsDeterministic() {
        Fixture startupLate = fixture(); startupLate.start(); startupLate.time.holdDueCallbacks();
        startupLate.time.advance(11); startupLate.adapter.emit(RuntimeEvent.Type.RUNTIME_LOADED, 11);
        startupLate.settle();
        check(startupLate.bridge.lastTerminalOutcomeForTest() == RuntimeBootstrap.State.TIMED_OUT
                        && startupLate.bridge.lastError().code() == RuntimeError.Code.STARTUP_TIMEOUT,
                "late startup milestone times out before delayed scheduler delivery");
        startupLate.time.releaseDueCallbacks(); startupLate.events.await(e -> e.state() == RuntimeBootstrap.State.TIMED_OUT);
        check(startupLate.events.count(e -> e.state() == RuntimeBootstrap.State.TIMED_OUT) == 1,
                "late timeout callback cannot replace rejected milestone outcome");
        startupLate.close();

        Fixture initLate = fixture(); initLate.start(); initLate.adapter.emit(RuntimeEvent.Type.RUNTIME_LOADED, 0);
        initLate.time.holdDueCallbacks(); initLate.time.advance(21);
        initLate.adapter.emit(RuntimeEvent.Type.INITIALIZED, 21); initLate.settle();
        check(initLate.bridge.lastError().code() == RuntimeError.Code.INITIALIZATION_TIMEOUT,
                "late initialization milestone cannot advance phase");
        initLate.time.releaseDueCallbacks(); initLate.events.await(e -> e.state() == RuntimeBootstrap.State.TIMED_OUT);
        initLate.close();

        Fixture frameLate = fixture(); frameLate.start(); frameLate.adapter.emit(RuntimeEvent.Type.RUNTIME_LOADED, 0);
        frameLate.adapter.emit(RuntimeEvent.Type.INITIALIZED, 0);
        frameLate.time.holdDueCallbacks(); frameLate.time.advance(31);
        frameLate.adapter.emit(RuntimeEvent.Type.FIRST_FRAME_PRESENTED, 31); frameLate.settle();
        check(frameLate.bridge.lastError().code() == RuntimeError.Code.FIRST_FRAME_TIMEOUT,
                "late first-frame milestone cannot advance phase");
        frameLate.time.releaseDueCallbacks(); frameLate.events.await(e -> e.state() == RuntimeBootstrap.State.TIMED_OUT);
        frameLate.close();

        Fixture startupBoundary = fixture(); startupBoundary.start(); startupBoundary.time.advance(10);
        startupBoundary.adapter.emit(RuntimeEvent.Type.RUNTIME_LOADED, 10); startupBoundary.settle();
        check(startupBoundary.bridge.state() == RuntimeBootstrap.State.RUNTIME_LOADED,
                "startup deadline is inclusive at exact timestamp");
        startupBoundary.close();

        Fixture initBoundary = fixture(); initBoundary.start(); initBoundary.adapter.emit(RuntimeEvent.Type.RUNTIME_LOADED, 0);
        initBoundary.time.advance(20); initBoundary.adapter.emit(RuntimeEvent.Type.INITIALIZED, 20); initBoundary.settle();
        check(initBoundary.bridge.state() == RuntimeBootstrap.State.INITIALIZED,
                "initialization deadline is inclusive at exact timestamp");
        initBoundary.close();

        Fixture frameBoundary = fixture(); frameBoundary.start(); frameBoundary.adapter.emit(RuntimeEvent.Type.RUNTIME_LOADED, 0);
        frameBoundary.adapter.emit(RuntimeEvent.Type.INITIALIZED, 0); frameBoundary.time.advance(30);
        frameBoundary.adapter.emit(RuntimeEvent.Type.FIRST_FRAME_PRESENTED, 30); frameBoundary.settle();
        check(frameBoundary.bridge.state() == RuntimeBootstrap.State.GAMEPLAY_READY,
                "first-frame deadline is inclusive at exact timestamp");
        frameBoundary.close();
    }
    private static void n15ShutdownWaitsForBlockedStartAndIsIdempotent() throws Exception {
        verifyPreflightInterruptionOwnership();
        verifyPreflightCompletionWinsInterruption();
        verifyClockFailureSettlesPreflight();
        Fixture preflight = fixture(); CountDownLatch capsEntered = new CountDownLatch(1), capsRelease = new CountDownLatch(1);
        preflight.adapter.blockCapabilities(capsEntered, capsRelease);
        AtomicReference<RuntimeBootstrap.StartResult> preflightResult = new AtomicReference<>();
        Thread preflightCaller = new Thread(() -> preflightResult.set(preflight.bridge.start(request(), SURFACE, preflight.events::add)));
        preflightCaller.start(); await(capsEntered);
        CompletableFuture<Void> preflightShutdown = preflight.bridge.shutdownAsync().toCompletableFuture();
        check(!preflightShutdown.isDone(), "shutdown waits for serialized preflight invocation");
        capsRelease.countDown(); join(preflightCaller);
        try { preflightShutdown.get(5, TimeUnit.SECONDS); } catch (Exception ex) { throw new AssertionError(ex); }
        check(preflightResult.get().status() == RuntimeBootstrap.ResultStatus.REJECTED, "shutdown prevents late preflight from allocating a session");
        preflight.close();

        Fixture f = fixture(); CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        f.adapter.blockStart(entered, release); f.start(); await(entered);
        CompletableFuture<Void> first = f.bridge.shutdownAsync().toCompletableFuture();
        CompletableFuture<Void> second = f.bridge.shutdownAsync().toCompletableFuture();
        second.cancel(false);
        f.bridge.shutdownAsync().toCompletableFuture().completeExceptionally(new IllegalStateException());
        f.bridge.shutdownAsync().toCompletableFuture().complete(null);
        check(!first.isDone(), "shutdown stage shared and pending for blocked adapter");
        release.countDown();
        try { first.get(5, TimeUnit.SECONDS); } catch (Exception ex) { throw new AssertionError(ex); }
        check(f.adapter.stopCalls() == 1 && f.adapter.releaseCalls() == 1, "shutdown serializes cleanup exactly once");
        f.close();

        Fixture gameplay = fixture(); gameplay.ready();
        try { gameplay.bridge.shutdownAsync().toCompletableFuture().get(5, TimeUnit.SECONDS); }
        catch (Exception ex) { throw new AssertionError(ex); }
        check(gameplay.events.count(e -> e.state() == RuntimeBootstrap.State.CANCELLED) == 1,
                "shutdown during gameplay produces one terminal cancellation");
        gameplay.close();

        Fixture cleanup = fixture(); cleanup.adapter.setAutoCompleteCleanup(false); cleanup.start();
        CountDownLatch stopEntered = new CountDownLatch(1), releaseEntered = new CountDownLatch(1);
        cleanup.adapter.observeCleanupEntries(stopEntered, releaseEntered); cleanup.bridge.stop(cleanup.session); await(stopEntered);
        CompletableFuture<Void> cleanupShutdown = cleanup.bridge.shutdownAsync().toCompletableFuture();
        check(!cleanupShutdown.isDone(), "shutdown joins existing cleanup");
        cleanup.adapter.completeStop(null); await(releaseEntered); cleanup.adapter.completeRelease(null);
        try { cleanupShutdown.get(5, TimeUnit.SECONDS); } catch (Exception ex) { throw new AssertionError(ex); }
        check(cleanup.adapter.stopCalls() == 1 && cleanup.adapter.releaseCalls() == 1, "shutdown does not duplicate cleanup");
        cleanup.close();

        Fixture ack = fixture(); ack.start();
        CountDownLatch acknowledged = new CountDownLatch(1), returnGate = new CountDownLatch(1);
        ack.adapter.releaseReturnGate = returnGate;
        ack.adapter.observeReleaseCallback(acknowledged);
        ack.bridge.stop(ack.session); await(acknowledged);
        check(ack.session.equals(ack.bridge.currentSession()) && ack.start().error().code() == RuntimeError.Code.SESSION_BUSY,
                "inline release ack does not release lease");
        List<Thread> owned = ack.bridge.workersForTest();
        CountDownLatch ending = new CountDownLatch(1), endGate = new CountDownLatch(1);
        ack.bridge.beforeActorExitForTest = () -> { ending.countDown(); await(endGate); };
        var completion = ack.bridge.shutdownAsync().toCompletableFuture();
        check(!completion.isDone(), "blocked release return retains ownership");
        returnGate.countDown(); await(ending);
        try {
            new RuntimeLifecycleCoordinator(ack.adapter, ack.time, ack.time);
            throw new AssertionError("constructor bypassed outstanding owner");
        } catch (IllegalStateException expected) { }
        AtomicReference<RuntimeBootstrap.State> finalState = new AtomicReference<>();
        Thread reader = new Thread(() -> finalState.set(ack.bridge.state()));
        reader.start();
        try { ack.bridge.awaitQueuedRequestForTest(); } catch (InterruptedException ex) { throw new AssertionError(ex); }
        endGate.countDown(); completion.join(); join(reader);
        check(finalState.get() == RuntimeBootstrap.State.APP_READY && owned.stream().noneMatch(Thread::isAlive),
                "admitted request settled and all three threads terminated");
        Fixture blockedSink = fixture(); CountDownLatch sinkEntered = new CountDownLatch(1), sinkRelease = new CountDownLatch(1);
        RuntimeBootstrap.StartResult sinkStart = blockedSink.bridge.start(request(), SURFACE, event -> {
            if (sinkEntered.getCount() > 0) { sinkEntered.countDown(); await(sinkRelease); }
            blockedSink.events.add(event);
        });
        blockedSink.session = sinkStart.session(); await(blockedSink.startObserved); await(sinkEntered);
        CompletableFuture<Void> sinkShutdown = blockedSink.bridge.shutdownAsync().toCompletableFuture();
        check(!sinkShutdown.isDone(), "shutdown waits while sink owns an in-flight delivery");
        sinkRelease.countDown();
        try { sinkShutdown.get(5, TimeUnit.SECONDS); } catch (Exception ex) { throw new AssertionError(ex); }
        blockedSink.close();

        Fixture retry = fixture(); CountDownLatch threw = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger attempts = new java.util.concurrent.atomic.AtomicInteger();
        List<RuntimeEvent> attemptsLog = new java.util.concurrent.CopyOnWriteArrayList<>();
        retry.bridge.deliveryFailedForTest = threw::countDown;
        retry.bridge.start(request(), SURFACE, event -> {
            attemptsLog.add(event);
            if (attempts.getAndIncrement() == 0) { throw new IllegalStateException("synthetic sink failure"); }
            retry.events.add(event);
        });
        await(threw); await(retry.startObserved);
        retry.adapter.emit(RuntimeEvent.Type.RUNTIME_LOADED, 0); retry.settle();
        boolean retried = retry.bridge.retryFailedEventDelivery();
        check(retried, "owner explicitly resumes failed outbox head");
        try { retry.bridge.shutdownAsync().toCompletableFuture().get(5, TimeUnit.SECONDS); }
        catch (Exception ex) { throw new AssertionError(ex); }
        check(attempts.get() >= 2 && attemptsLog.get(0) == attemptsLog.get(1), "sink retry is ordered and may repeat the failed event");
        retry.close();
    }
    private static void verifyPreflightInterruptionOwnership() throws Exception {
        Fixture f = fixture();
        CountDownLatch capsEntered = new CountDownLatch(1), capsRelease = new CountDownLatch(1);
        CountDownLatch preflightSettled = new CountDownLatch(1);
        f.adapter.blockCapabilities(capsEntered, capsRelease);
        f.bridge.preflightSettledForTest = preflightSettled::countDown;
        AtomicReference<RuntimeBootstrap.StartResult> result = new AtomicReference<>();
        AtomicReference<Boolean> interruptRestored = new AtomicReference<>(false);
        Thread caller = new Thread(() -> {
            result.set(f.bridge.start(request(), SURFACE, f.events::add));
            interruptRestored.set(Thread.currentThread().isInterrupted());
        });
        caller.start(); await(capsEntered); caller.interrupt(); join(caller);
        check(result.get().status() == RuntimeBootstrap.ResultStatus.REJECTED && interruptRestored.get(),
                "interrupt wins pending preflight and interrupt status is restored");
        CompletableFuture<Void> shutdown = f.bridge.shutdownAsync().toCompletableFuture();
        check(!shutdown.isDone(), "shutdown retains ownership while capability discovery is still active");
        capsRelease.countDown(); await(preflightSettled);
        check(f.bridge.sessionForTest() == null && f.adapter.startCalls() == 0,
                "late capability discovery after cancellation cannot allocate or start a session");
        try { shutdown.get(5, TimeUnit.SECONDS); } catch (Exception ex) { throw new AssertionError(ex); }
        f.close();
    }
    private static void verifyPreflightCompletionWinsInterruption() throws Exception {
        Fixture f = fixture();
        CountDownLatch capsEntered = new CountDownLatch(1), capsRelease = new CountDownLatch(1);
        CountDownLatch completionClaimed = new CountDownLatch(1), finishCompletion = new CountDownLatch(1);
        f.adapter.blockCapabilities(capsEntered, capsRelease);
        f.bridge.afterPreflightCompletionClaimForTest = () -> {
            completionClaimed.countDown();
            await(finishCompletion);
        };
        AtomicReference<RuntimeBootstrap.StartResult> result = new AtomicReference<>();
        AtomicReference<Boolean> interruptRestored = new AtomicReference<>(false);
        Thread caller = new Thread(() -> {
            result.set(f.bridge.start(request(), SURFACE, f.events::add));
            interruptRestored.set(Thread.currentThread().isInterrupted());
        });
        caller.start(); await(capsEntered); capsRelease.countDown(); await(completionClaimed);
        caller.interrupt(); finishCompletion.countDown(); join(caller); await(f.startObserved);
        check(result.get().status() == RuntimeBootstrap.ResultStatus.ACCEPTED
                        && result.get().session().equals(f.bridge.currentSession()) && interruptRestored.get(),
                "completion claim wins the race and caller receives the accepted session with interrupt restored");
        f.close();
    }
    private static void verifyClockFailureSettlesPreflight() throws Exception {
        ManualTime scheduler = new ManualTime();
        CountDownLatch secondRead = new CountDownLatch(1), allowThrow = new CountDownLatch(1);
        AtomicInteger reads = new AtomicInteger();
        RuntimeLifecycleCoordinator.MonotonicClock clock = () -> {
            if (reads.incrementAndGet() == 2) {
                secondRead.countDown();
                await(allowThrow);
                throw new IllegalStateException("synthetic monotonic clock failure");
            }
            return 0;
        };
        FakeRuntimeAdapter adapter = new FakeRuntimeAdapter(ALL, ALL);
        Collector events = new Collector();
        RuntimeLifecycleCoordinator bridge = new RuntimeLifecycleCoordinator(adapter, clock, scheduler);
        AtomicReference<RuntimeBootstrap.StartResult> result = new AtomicReference<>();
        Thread caller = new Thread(() -> result.set(bridge.start(request(), SURFACE, events::add)));
        caller.start(); await(secondRead);
        CompletableFuture<Void> shutdown = bridge.shutdownAsync().toCompletableFuture();
        check(!shutdown.isDone(), "shutdown cannot complete while admitted caller result remains unsettled");
        allowThrow.countDown(); join(caller);
        check(result.get().status() == RuntimeBootstrap.ResultStatus.REJECTED
                        && result.get().error().code() == RuntimeError.Code.ADAPTER_FAILURE,
                "clock exception resolves the admitted request as an explicit failure");
        try { shutdown.get(5, TimeUnit.SECONDS); } catch (Exception ex) { throw new AssertionError(ex); }
        check(bridge.sessionForTest() == null && adapter.startCalls() == 0,
                "clock failure settles without orphan session or adapter start");
    }
    private static void n16FailureStopCancellationFirstCauseRace() throws Exception {
        Fixture f = fixture(); f.adapter.setAutoCompleteCleanup(false); f.ready(); RuntimeSession s = f.session;
        CountDownLatch stopEntered = new CountDownLatch(1), releaseEntered = new CountDownLatch(1);
        f.adapter.observeCleanupEntries(stopEntered, releaseEntered);
        CyclicBarrier gate = new CyclicBarrier(4);
        Thread failure = new Thread(() -> { awaitBarrier(gate); f.adapter.emit(RuntimeEvent.Type.RUNTIME_FAILED, 1); });
        Thread stop = new Thread(() -> { awaitBarrier(gate); f.bridge.stop(s); });
        Thread cancel = new Thread(() -> { awaitBarrier(gate); f.bridge.cancel(s); });
        failure.start(); stop.start(); cancel.start(); awaitBarrier(gate);
        join(failure); join(stop); join(cancel); f.settle();
        await(stopEntered);
        RuntimeBootstrap.State first = f.bridge.lastTerminalOutcomeForTest();
        check(first == RuntimeBootstrap.State.FAILED || first == RuntimeBootstrap.State.STOPPED
                || first == RuntimeBootstrap.State.CANCELLED, "one linearized terminal cause owns the race");
        RuntimeAdapter.CleanupCompletion stopCallback = f.adapter.lastStopCompletion();
        if (stopCallback != null) stopCallback.complete(null);
        await(releaseEntered); f.settle();
        RuntimeAdapter.CleanupCompletion releaseCallback = f.adapter.lastReleaseCompletion();
        if (releaseCallback != null) releaseCallback.complete(null);
        f.events.await(e -> e.state() == first);
        check(f.adapter.stopCalls() == 1 && f.adapter.releaseCalls() == 1, "race produces one cleanup sequence");
        check(f.events.count(e -> e.state() == RuntimeBootstrap.State.FAILED
                || e.state() == RuntimeBootstrap.State.STOPPED || e.state() == RuntimeBootstrap.State.CANCELLED) == 1,
                "later terminal causes do not replace the first");
    }
    private static void n17ClockFailureSettlesAdmissionAndPreflight() {
        Fixture admission = new Fixture(true); admission.injectedClock.failAt(1);
        RuntimeBootstrap.StartResult rejected = admission.bridge.start(request(), SURFACE, admission.events::add);
        check(rejected.status() == RuntimeBootstrap.ResultStatus.REJECTED
                        && rejected.error().code() == RuntimeError.Code.ADAPTER_FAILURE
                        && rejected.error().diagnostic().equals("monotonic clock failure"),
                "admission clock failure returns fixed terminal result");
        check(admission.adapter.capabilitiesCalls() == 0 && admission.bridge.sessionForTest() == null,
                "admission failure does not admit preflight or allocate a session");
        shutdown(admission.bridge); admission.close();

        Fixture preflight = new Fixture(true); preflight.injectedClock.failAt(2);
        RuntimeBootstrap.StartResult postPreflight = preflight.bridge.start(request(), SURFACE, preflight.events::add);
        check(postPreflight.status() == RuntimeBootstrap.ResultStatus.REJECTED
                        && postPreflight.error().code() == RuntimeError.Code.ADAPTER_FAILURE
                        && postPreflight.error().diagnostic().equals("monotonic clock failure"),
                "post-preflight clock failure settles admitted caller");
        check(preflight.adapter.capabilitiesCalls() == 1 && preflight.adapter.startCalls() == 0
                        && preflight.bridge.sessionForTest() == null,
                "post-preflight failure creates no orphan session or adapter start");
        shutdown(preflight.bridge); preflight.close();
    }
    private static void n18ClockFailureDoesNotPartiallyAdvanceLifecycle() {
        verifyLifecycleClockFailure(3, RuntimeEvent.Type.RUNTIME_LOADED);
        verifyLifecycleClockFailure(4, RuntimeEvent.Type.INITIALIZED);
        verifyLifecycleClockFailure(5, RuntimeEvent.Type.FIRST_FRAME_PRESENTED);
        Fixture deadline = new Fixture(true); deadline.start(); deadline.injectedClock.failAt(3);
        deadline.time.advance(10); deadline.settle();
        deadline.events.await(e -> e.state() == RuntimeBootstrap.State.FAILED);
        check(deadline.bridge.lastError().code() == RuntimeError.Code.ADAPTER_FAILURE
                        && deadline.adapter.stopCalls() == 1 && deadline.adapter.releaseCalls() == 1
                        && deadline.bridge.sessionForTest() == null,
                "clock failure during deadline callback triggers cleanup without retrying clock");
        shutdown(deadline.bridge); deadline.close();
    }
    private static void verifyLifecycleClockFailure(int failingRead, RuntimeEvent.Type failingMilestone) {
        Fixture f = new Fixture(true); f.injectedClock.failAt(failingRead); f.start();
        if (failingRead >= 4) f.adapter.emit(RuntimeEvent.Type.RUNTIME_LOADED, 0);
        if (failingRead >= 5) f.adapter.emit(RuntimeEvent.Type.INITIALIZED, 0);
        f.adapter.emit(failingMilestone, 0); f.settle();
        f.events.await(e -> e.state() == RuntimeBootstrap.State.FAILED);
        check(f.bridge.lastTerminalOutcomeForTest() == RuntimeBootstrap.State.FAILED
                        && f.bridge.lastError().code() == RuntimeError.Code.ADAPTER_FAILURE
                        && f.bridge.lastError().diagnostic().equals("monotonic clock failure"),
                failingMilestone + " clock failure becomes deterministic coordinator failure");
        check(f.events.count(e -> e.type() == failingMilestone) == 0
                        && f.events.count(e -> e.type() == RuntimeEvent.Type.GAMEPLAY_READY) == 0,
                failingMilestone + " is not partially published or marked ready");
        check(f.adapter.stopCalls() == 1 && f.adapter.releaseCalls() == 1
                        && f.bridge.sessionForTest() == null,
                failingMilestone + " failure cleans exactly once and releases the lease");
        shutdown(f.bridge); f.close();
    }
    private static void n19ClockFailureCannotBlockTerminationOrShutdown() {
        Fixture f = new Fixture(true); f.adapter.setAutoCompleteCleanup(false); f.start();
        check(f.injectedClock.reads() == 2, "preflight has the two expected successful clock samples");
        CountDownLatch stopEntered = new CountDownLatch(1), releaseEntered = new CountDownLatch(1);
        CountDownLatch released = new CountDownLatch(1);
        f.adapter.observeCleanupEntries(stopEntered, releaseEntered);
        f.bridge.sessionReleasedForTest = released::countDown;
        f.injectedClock.failPermanently();
        f.bridge.stop(f.session); await(stopEntered);
        check(f.injectedClock.reads() == 2 && f.adapter.stopCalls() == 1,
                "beginTermination uses cached timestamp and schedules stop without reading failed clock");
        f.adapter.completeStop(null); await(releaseEntered);
        CompletableFuture<Void> shutdown = f.bridge.shutdownAsync().toCompletableFuture();
        check(!shutdown.isDone(), "shutdown retains session ownership until release acknowledgement");
        f.adapter.completeRelease(null); await(released);
        f.events.await(e -> e.state() == RuntimeBootstrap.State.STOPPED);
        try { shutdown.get(5, TimeUnit.SECONDS); } catch (Exception ex) { throw new AssertionError(ex); }
        check(f.injectedClock.reads() == 2 && f.bridge.sessionForTest() == null
                        && f.adapter.stopCalls() == 1 && f.adapter.releaseCalls() == 1,
                "terminal reporting and finishSession do not read the failed clock or duplicate cleanup");
        check(f.bridge.workersForTest().stream().noneMatch(Thread::isAlive),
                "shutdown completes only after coordinator workers terminate");
        f.close();
    }
    private static void n20ClockFailurePrecedesActionReservation() {
        Fixture f = new Fixture(true); f.ready();
        check(f.bridge.actionCreditsForTest() == 0 && f.bridge.lastActionSequenceForTest() == 0,
                "action credits and sequence start unreserved");
        f.injectedClock.failNext();
        RuntimeAction.Interact action = new RuntimeAction.Interact(
                "act-" + f.session.generation() + "-1", f.session, 1);
        RuntimeBootstrap.ActionResult result = f.bridge.requestAction(f.session, action);
        check(result.status() == RuntimeBootstrap.CommandStatus.REJECTED
                        && result.error().code() == RuntimeError.Code.ADAPTER_FAILURE,
                "action admission reports clock failure before acceptance");
        f.events.await(e -> e.state() == RuntimeBootstrap.State.FAILED);
        check(f.bridge.actionCreditsForTest() == 0 && f.bridge.lastActionSequenceForTest() == 0
                        && f.adapter.actionCalls() == 0,
                "failed timestamp sample leaves no action reservation, consumed sequence, or adapter call");
        check(f.adapter.stopCalls() == 1 && f.adapter.releaseCalls() == 1
                        && f.bridge.sessionForTest() == null,
                "clock failure terminates and releases the active session");
        shutdown(f.bridge); f.close();
    }
    private static void n21OldCallbackCannotObserveNewGenerationAction() {
        Fixture f = fixture(); f.start();
        RuntimeSession old = f.session;
        RuntimeBootstrap.RuntimeEventSink oldSink = f.adapter.eventSink();
        f.bridge.cancel(old); f.events.await(e -> e.state() == RuntimeBootstrap.State.CANCELLED);
        f.ready();
        RuntimeSession current = f.session;
        check(current.generation() > old.generation(), "new session has a higher generation");
        RuntimeAction.Interact action = new RuntimeAction.Interact(
                "act-" + current.generation() + "-1", current, 1);
        check(f.bridge.requestAction(current, action).status() == RuntimeBootstrap.CommandStatus.ACCEPTED,
                "new generation action is accepted");
        f.adapter.awaitActionCalls(1);
        long staleBefore = f.bridge.staleCallbackCount();
        oldSink.onEvent(RuntimeEvent.adapter(RuntimeEvent.Type.ACTION_OBSERVED, current, 4, 0,
                null, action.actionId(), action.sequence(), null));
        f.settle();
        check(f.bridge.staleCallbackCount() == staleBefore + 1
                        && f.events.count(e -> e.type() == RuntimeEvent.Type.ACTION_OBSERVED) == 0
                        && f.bridge.state() == RuntimeBootstrap.State.GAMEPLAY_READY,
                "generation A callback cannot observe or consume generation B action");
        f.adapter.emitActionObserved(action.actionId(), action.sequence(), 0);
        f.events.await(e -> e.type() == RuntimeEvent.Type.ACTION_OBSERVED);
        check(f.events.count(e -> e.type() == RuntimeEvent.Type.ACTION_OBSERVED
                        && e.session().equals(current) && e.actionSequence() == 1) == 1,
                "current callback can still deliver the pending action observation exactly once");
        f.close();
    }
    private static void n22InterruptedControlIngressAndCallControlAreReliable() throws Exception {
        Fixture f = fixture();
        CountDownLatch actorHeld = new CountDownLatch(1), releaseActor = new CountDownLatch(1);
        saturateControlQueue(f, actorHeld, releaseActor);
        CountDownLatch waiting = new CountDownLatch(1), interrupted = new CountDownLatch(1), executed = new CountDownLatch(1);
        AtomicInteger deliveries = new AtomicInteger();
        AtomicReference<Boolean> interruptRestored = new AtomicReference<>(false);
        f.bridge.controlPostWaitingForTest = waiting;
        f.bridge.controlPostInterruptedForTest = interrupted;
        Thread poster = new Thread(() -> {
            f.bridge.postControlForTest(() -> {
                deliveries.incrementAndGet();
                executed.countDown();
            });
            interruptRestored.set(Thread.currentThread().isInterrupted());
        });
        poster.start(); await(waiting); poster.interrupt(); await(interrupted);
        check(poster.isAlive() && deliveries.get() == 0,
                "interrupted required poster remains bounded-waiting until queue capacity opens");
        releaseActor.countDown(); await(executed); join(poster);
        check(deliveries.get() == 1 && interruptRestored.get(),
                "required task is accepted and executed exactly once with interrupt restored");

        CountDownLatch actorHeldAgain = new CountDownLatch(1), releaseActorAgain = new CountDownLatch(1);
        saturateControlQueue(f, actorHeldAgain, releaseActorAgain);
        CountDownLatch callWaiting = new CountDownLatch(1), callInterrupted = new CountDownLatch(1);
        AtomicInteger controlCalls = new AtomicInteger();
        AtomicReference<String> callResult = new AtomicReference<>();
        AtomicReference<Boolean> callInterruptRestored = new AtomicReference<>(false);
        AtomicReference<Throwable> callFailure = new AtomicReference<>();
        f.bridge.controlPostWaitingForTest = callWaiting;
        f.bridge.controlPostInterruptedForTest = callInterrupted;
        Thread synchronous = new Thread(() -> {
            try {
                callResult.set(f.bridge.callControlForTest(() -> {
                    controlCalls.incrementAndGet();
                    return "completed";
                }));
            } catch (Throwable ex) { callFailure.set(ex); }
            callInterruptRestored.set(Thread.currentThread().isInterrupted());
        });
        synchronous.start(); await(callWaiting); synchronous.interrupt(); await(callInterrupted);
        check(synchronous.isAlive() && controlCalls.get() == 0,
                "callControl waits for acceptance without bypassing bounded capacity");
        releaseActorAgain.countDown(); join(synchronous);
        check(callFailure.get() == null && "completed".equals(callResult.get())
                        && controlCalls.get() == 1 && callInterruptRestored.get(),
                "accepted callControl task executes once, returns its result, and restores interruption");
        f.close();
    }
    private static void n23InterruptedReleaseCompletionCannotStrandLease() throws Exception {
        Fixture f = fixture(); f.adapter.setAutoCompleteCleanup(false); f.start();
        CountDownLatch stopEntered = new CountDownLatch(1), releaseEntered = new CountDownLatch(1);
        CountDownLatch releaseReturned = new CountDownLatch(1), sessionReleased = new CountDownLatch(1);
        f.adapter.observeCleanupEntries(stopEntered, releaseEntered);
        f.bridge.releaseReturnedForTest = releaseReturned::countDown;
        f.bridge.sessionReleasedForTest = sessionReleased::countDown;
        f.bridge.stop(f.session); await(stopEntered);
        f.adapter.completeStop(null); await(releaseEntered); await(releaseReturned);

        CountDownLatch actorHeld = new CountDownLatch(1), releaseActor = new CountDownLatch(1);
        saturateControlQueue(f, actorHeld, releaseActor);
        CompletableFuture<Void> shutdown = f.bridge.shutdownAsync().toCompletableFuture();
        check(!shutdown.isDone(), "shutdown remains pending while release acknowledgement is outstanding");
        CountDownLatch callbackWaiting = new CountDownLatch(1), callbackInterrupted = new CountDownLatch(1);
        CountDownLatch callbackReturned = new CountDownLatch(1);
        AtomicReference<Boolean> interruptRestored = new AtomicReference<>(false);
        f.bridge.controlPostWaitingForTest = callbackWaiting;
        f.bridge.controlPostInterruptedForTest = callbackInterrupted;
        Thread completionCaller = new Thread(() -> {
            f.adapter.completeRelease(null);
            interruptRestored.set(Thread.currentThread().isInterrupted());
            callbackReturned.countDown();
        });
        completionCaller.start(); await(callbackWaiting); completionCaller.interrupt();
        await(callbackInterrupted);
        check(f.bridge.sessionForTest() != null && completionCaller.isAlive() && !shutdown.isDone(),
                "lease, shutdown, and interrupted release callback remain pending until actor capacity returns");
        releaseActor.countDown(); await(callbackReturned); join(completionCaller); await(sessionReleased);
        f.events.await(e -> e.state() == RuntimeBootstrap.State.STOPPED);
        check(interruptRestored.get() && f.bridge.sessionForTest() == null
                        && f.adapter.stopCalls() == 1 && f.adapter.releaseCalls() == 1,
                "release completion is processed exactly once and releases the session lease");
        try { shutdown.get(5, TimeUnit.SECONDS); } catch (Exception ex) { throw new AssertionError(ex); }
        check(f.bridge.workersForTest().stream().noneMatch(Thread::isAlive),
                "shutdown completes after actor, adapter, and delivery workers terminate");
        f.close();
    }
    private static void saturateControlQueue(Fixture fixture, CountDownLatch actorHeld,
                                             CountDownLatch releaseActor) {
        fixture.bridge.postControlForTest(() -> {
            actorHeld.countDown();
            await(releaseActor);
        });
        await(actorHeld);
        fixture.bridge.fillControlForTest();
    }
    private static void awaitBarrier(CyclicBarrier barrier) {
        try { barrier.await(5, TimeUnit.SECONDS); } catch (Exception ex) { throw new AssertionError(ex); }
    }

    @FunctionalInterface private interface TestBody { void run() throws Exception; }
    private record RegisteredTest(String id, String method, TestBody body) { }
    private static List<RegisteredTest> registry() {
        return List.of(
                new RegisteredTest("B01", "b01PreflightUsesAdapterWorker", RuntimeBridgeContractTest::b01PreflightUsesAdapterWorker),
                new RegisteredTest("B02", "b02StartupDeadlineIsPhaseSpecific", RuntimeBridgeContractTest::b02StartupDeadlineIsPhaseSpecific),
                new RegisteredTest("B03", "b03CancelDuringStartWaitsForReturn", RuntimeBridgeContractTest::b03CancelDuringStartWaitsForReturn),
                new RegisteredTest("B04", "b04PreflightRejectsUnsupportedRequest", RuntimeBridgeContractTest::b04PreflightRejectsUnsupportedRequest),
                new RegisteredTest("B05", "b05CoordinatorOwnsReadiness", RuntimeBridgeContractTest::b05CoordinatorOwnsReadiness),
                new RegisteredTest("B06", "b06ReleaseFollowsStopFailure", RuntimeBridgeContractTest::b06ReleaseFollowsStopFailure),
                new RegisteredTest("B07", "b07RuntimeCapabilityDenialFailsSession", RuntimeBridgeContractTest::b07RuntimeCapabilityDenialFailsSession),
                new RegisteredTest("B08", "b08LateCallbackCannotReviveTerminalSession", RuntimeBridgeContractTest::b08LateCallbackCannotReviveTerminalSession),
                new RegisteredTest("B09", "b09RecoveryUsesHigherGeneration", RuntimeBridgeContractTest::b09RecoveryUsesHigherGeneration),
                new RegisteredTest("B10", "b10FirstFrameBeforeInitFails", RuntimeBridgeContractTest::b10FirstFrameBeforeInitFails),
                new RegisteredTest("B11", "b11InputSequenceAndAxisValidation", RuntimeBridgeContractTest::b11InputSequenceAndAxisValidation),
                new RegisteredTest("B12", "b12ActionAcceptanceIsNotObservation", RuntimeBridgeContractTest::b12ActionAcceptanceIsNotObservation),
                new RegisteredTest("B13", "b13FakeDoesNotClaimGameplay", RuntimeBridgeContractTest::b13FakeDoesNotClaimGameplay),
                new RegisteredTest("B14", "b14DuplicateStartDoesNotAllocateSession", RuntimeBridgeContractTest::b14DuplicateStartDoesNotAllocateSession),
                new RegisteredTest("B15", "b15LeaseHeldUntilReleaseCallback", RuntimeBridgeContractTest::b15LeaseHeldUntilReleaseCallback),
                new RegisteredTest("B16", "b16DuplicateCleanupCompletionIsIdempotent", RuntimeBridgeContractTest::b16DuplicateCleanupCompletionIsIdempotent),
                new RegisteredTest("B17", "b17ManualDeadlineUsesInjectedClock", RuntimeBridgeContractTest::b17ManualDeadlineUsesInjectedClock),
                new RegisteredTest("B18", "b18SurfaceLossIsTerminal", RuntimeBridgeContractTest::b18SurfaceLossIsTerminal),
                new RegisteredTest("N01", "n01ActorAndAdapterWorkerAreSeparated", RuntimeBridgeContractTest::n01ActorAndAdapterWorkerAreSeparated),
                new RegisteredTest("N02", "n02InlineAndAsyncCallbacksReturnThroughActor", RuntimeBridgeContractTest::n02InlineAndAsyncCallbacksReturnThroughActor),
                new RegisteredTest("N03", "n03StaleGenerationCallbackRejected", RuntimeBridgeContractTest::n03StaleGenerationCallbackRejected),
                new RegisteredTest("N04", "n04StopInvalidatesQueuedInput", RuntimeBridgeContractTest::n04StopInvalidatesQueuedInput),
                new RegisteredTest("N05", "n05CapabilityDeclarationMustBeSubset", RuntimeBridgeContractTest::n05CapabilityDeclarationMustBeSubset),
                new RegisteredTest("N06", "n06LifecycleTimestampRegressionFails", RuntimeBridgeContractTest::n06LifecycleTimestampRegressionFails),
                new RegisteredTest("N07", "n07CommandSequenceAndTimestampValidation", RuntimeBridgeContractTest::n07CommandSequenceAndTimestampValidation),
                new RegisteredTest("N08", "n08ActionIdentifierIsCoordinatorIssued", RuntimeBridgeContractTest::n08ActionIdentifierIsCoordinatorIssued),
                new RegisteredTest("N09", "n09SchedulerNullHandleFailsClosed", RuntimeBridgeContractTest::n09SchedulerNullHandleFailsClosed),
                new RegisteredTest("N10", "n10EveryExternalStringIsSanitized", RuntimeBridgeContractTest::n10EveryExternalStringIsSanitized),
                new RegisteredTest("N11", "n11ExternalPackageCanUsePublicApi", RuntimeBridgeContractTest::n11ExternalPackageCanUsePublicApi),
                new RegisteredTest("N12", "n12BlockedSinkPreservesMilestones", RuntimeBridgeContractTest::n12BlockedSinkPreservesMilestones),
                new RegisteredTest("N13", "n13RetryDispositionIsStable", RuntimeBridgeContractTest::n13RetryDispositionIsStable),
                new RegisteredTest("N14", "n14DeadlineBoundaryIsDeterministic", RuntimeBridgeContractTest::n14DeadlineBoundaryIsDeterministic),
                new RegisteredTest("N15", "n15ShutdownWaitsForBlockedStartAndIsIdempotent", RuntimeBridgeContractTest::n15ShutdownWaitsForBlockedStartAndIsIdempotent),
                new RegisteredTest("N16", "n16FailureStopCancellationFirstCauseRace", RuntimeBridgeContractTest::n16FailureStopCancellationFirstCauseRace),
                new RegisteredTest("N17", "n17ClockFailureSettlesAdmissionAndPreflight", RuntimeBridgeContractTest::n17ClockFailureSettlesAdmissionAndPreflight),
                new RegisteredTest("N18", "n18ClockFailureDoesNotPartiallyAdvanceLifecycle", RuntimeBridgeContractTest::n18ClockFailureDoesNotPartiallyAdvanceLifecycle),
                new RegisteredTest("N19", "n19ClockFailureCannotBlockTerminationOrShutdown", RuntimeBridgeContractTest::n19ClockFailureCannotBlockTerminationOrShutdown),
                new RegisteredTest("N20", "n20ClockFailurePrecedesActionReservation", RuntimeBridgeContractTest::n20ClockFailurePrecedesActionReservation),
                new RegisteredTest("N21", "n21OldCallbackCannotObserveNewGenerationAction", RuntimeBridgeContractTest::n21OldCallbackCannotObserveNewGenerationAction),
                new RegisteredTest("N22", "n22InterruptedControlIngressAndCallControlAreReliable", RuntimeBridgeContractTest::n22InterruptedControlIngressAndCallControlAreReliable),
                new RegisteredTest("N23", "n23InterruptedReleaseCompletionCannotStrandLease", RuntimeBridgeContractTest::n23InterruptedReleaseCompletionCannotStrandLease));
    }
    private static void validateRegistry(List<RegisteredTest> tests) {
        Set<String> expected = new HashSet<>();
        for (int i = 1; i <= 18; i++) expected.add("B%02d".formatted(i));
        for (int i = 1; i <= 23; i++) expected.add("N%02d".formatted(i));
        Set<String> ids = new HashSet<>(), methods = new HashSet<>();
        for (RegisteredTest test : tests) {
            check(ids.add(test.id()), "duplicate registry ID");
            check(methods.add(test.method()), "duplicate test method");
        }
        check(ids.equals(expected) && tests.size() == 41, "registry must contain exact B/N IDs");
        check(capacity("ACTOR_ORDINARY_CAPACITY") == 64 && capacity("ACTOR_CONTROL_CAPACITY") == 16
                && capacity("ADAPTER_ORDINARY_CAPACITY") == 64 && capacity("ADAPTER_CONTROL_CAPACITY") == 4
                && capacity("PHASE_DEADLINE_SLOTS") == 3 && capacity("ACTION_CAPACITY") == 32
                && capacity("LIFECYCLE_RESERVATIONS_PER_SESSION") == 4
                && capacity("GLOBAL_LIFECYCLE_RESERVATIONS") == 8
                && capacity("OPTIONAL_CAPACITY") == 8 && capacity("OUTBOX_CAPACITY") == 48
                && capacity("DELIVERY_WORKER_PENDING_CAPACITY") == 1
                && capacity("CALLBACK_REORDER_CAPACITY") == 43, "bounded queue capacities match approved matrix");
    }
    private static int capacity(String name) {
        try {
            var field = RuntimeLifecycleCoordinator.class.getDeclaredField(name);
            field.setAccessible(true);
            return field.getInt(null);
        } catch (ReflectiveOperationException ex) { throw new AssertionError("missing capacity " + name, ex); }
    }
    public static void main(String[] args) throws Exception {
        List<RegisteredTest> tests = registry(); validateRegistry(tests);
        Map<String, Integer> executions = new HashMap<>();
        List<String> executed = new ArrayList<>();
        try {
            for (RegisteredTest test : tests) {
                test.body().run();
                executions.merge(test.id(), 1, Integer::sum);
                executed.add(test.id());
                System.out.println("PASS " + test.id() + " " + test.method());
                closeFixtures();
            }
            check(executed.size() == tests.size(), "executed count derived from registry");
            check(executions.size() == tests.size() && executions.values().stream().allMatch(n -> n == 1),
                    "each registered ID executed exactly once");
            System.out.println("RUNTIME_BRIDGE_CONTRACT_TESTS_PASS " + executed.size());
        } finally { closeFixtures(); }
    }
}
