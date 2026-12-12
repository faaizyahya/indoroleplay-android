package host.runtimebridge;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Runtime-neutral coordinator. Lifecycle state belongs to a bounded actor;
 * all adapter and event-sink invocations run on separate single workers.
 */
public final class RuntimeLifecycleCoordinator implements RuntimeBootstrap, AutoCloseable {
    @FunctionalInterface public interface MonotonicClock { long nowNanos(); }
    @FunctionalInterface public interface Cancellable { void cancel(); }
    @FunctionalInterface public interface Scheduler { Cancellable scheduleAt(long deadlineNanos, Runnable task); }

    private static final int ACTOR_ORDINARY_CAPACITY = 64;
    private static final int ACTOR_CONTROL_CAPACITY = 16;
    private static final int ADAPTER_ORDINARY_CAPACITY = 64;
    private static final int ADAPTER_CONTROL_CAPACITY = 4;
    private static final int DELIVERY_WORKER_PENDING_CAPACITY = 1;
    private static final int CALLBACK_REORDER_CAPACITY = 43;
    private static final int PHASE_DEADLINE_SLOTS = 3;
    private static final int ACTION_CAPACITY = 32;
    private static final int OPTIONAL_CAPACITY = 8;
    private static final int OUTBOX_CAPACITY = 48;
    private static final int LIFECYCLE_RESERVATIONS_PER_SESSION = 4;
    private static final int GLOBAL_LIFECYCLE_RESERVATIONS = 8;
    private static final AtomicBoolean PROCESS_OWNER = new AtomicBoolean();

    private enum Phase { STARTUP, INITIALIZATION, FIRST_FRAME }
    private enum Reservation { LIFECYCLE, ACTION, OPTIONAL }
    private record ActionKey(String id, long sequence) { }
    private record Delivery(RuntimeEventSink sink, RuntimeEvent event, Reservation reservation,
                            long generation, boolean terminal, String optionalKey) { }
    private record ActionEntry(RuntimeAction action, RuntimeAction dispatchAction) { }

    private final RuntimeAdapter adapter;
    private final MonotonicClock clock;
    private final Scheduler scheduler;
    private final SerialActor actor;
    private final AdapterWorker adapterWorker;
    private final DeliveryWorker deliveryWorker;
    private final CompletableFuture<Void> shutdownCompletion = new CompletableFuture<>();
    private final CompletionStage<Void> shutdownView = shutdownCompletion.minimalCompletionStage();
    private final Deque<Delivery> outbox = new ArrayDeque<>();
    private final Map<ActionKey, ActionEntry> pendingActions = new LinkedHashMap<>();
    private final TreeMap<Long, RuntimeEvent> orderedCallbacks = new TreeMap<>();
    private final Map<String, Delivery> optionalByKey = new LinkedHashMap<>();
    private final Map<Long, Integer> lifecycleReservedByGeneration = new LinkedHashMap<>();
    private final Map<Long, Integer> lifecycleDeliveredByGeneration = new LinkedHashMap<>();
    private final AtomicBoolean shutdownRequested = new AtomicBoolean();

    // Actor-confined state.
    private State state = State.APP_READY;
    private volatile RuntimeSession session;
    private RuntimeRequest request;
    private SurfaceHandle surface;
    private RuntimeEventSink sink;
    private RuntimeCapabilities supported;
    private RuntimeCapabilities declared;
    private RuntimeError lastError;
    private RuntimeError cleanupError;
    private State terminalOutcome;
    private State lastTerminalOutcome;
    private long nextSessionId;
    private long nextGeneration;
    private long coordinatorSequence;
    private long lastAdapterSequence;
    private long lastObservationTime = -1;
    private long lastInputSequence;
    private long lastActionSequence;
    private long lastInputTime = -1;
    private long lastActionTime = -1;
    private long lastClockNanos;
    private boolean hasClockSample;
    private long sessionStartTime;
    private int lifecycleReservationsHeld;
    private int actionCredits;
    private int optionalDrops;
    private InputFrame latestInput;
    private boolean inputDrainQueued;
    private boolean callbacksValid;
    private boolean releaseReturned;
    private volatile long staleCallbacks;
    private boolean stopInvoked;
    private boolean stopCompleted;
    private boolean releaseInvoked;
    private boolean releaseCompleted;
    private boolean adapterBusy;
    private boolean deliveryInFlight;
    private boolean deliveryPaused;
    private boolean adapterWorkerEnded;
    private boolean deliveryWorkerEnded;
    private boolean actorClosing;
    private Phase activePhase;
    private long activeDeadline;
    private TimerTicket timer;
    private PreflightTicket preflightTicket;
    volatile Runnable afterPreflightCompletionClaimForTest;
    volatile Runnable preflightSettledForTest;
    volatile java.util.concurrent.CountDownLatch controlPostWaitingForTest;
    volatile java.util.concurrent.CountDownLatch controlPostInterruptedForTest;
    volatile Runnable releaseReturnedForTest;

    private static final class PreflightTicket {
        final CompletableFuture<StartResult> result = new CompletableFuture<>();
        private boolean completionClaimed;
        private boolean cancelledByCaller;
        private boolean settled;

        synchronized boolean claimCompletion() {
            if (completionClaimed || cancelledByCaller || settled) return false;
            completionClaimed = true;
            return true;
        }
        synchronized boolean cancelForInterruptedCaller() {
            if (completionClaimed || cancelledByCaller || settled) return false;
            cancelledByCaller = true;
            return true;
        }
        synchronized void settle(StartResult value) {
            if (settled) return;
            settled = true;
            result.complete(value);
        }
    }
    private record StartAdmission(PreflightTicket ticket, StartResult immediate) { }
    private record CallOutcome<T>(T value, boolean interrupted) { }

    public RuntimeLifecycleCoordinator(RuntimeAdapter adapter, MonotonicClock clock, Scheduler scheduler) {
        this.adapter = Objects.requireNonNull(adapter, "adapter");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        if (!PROCESS_OWNER.compareAndSet(false, true))
            throw new IllegalStateException("another runtime coordinator still owns process workers");
        this.actor = new SerialActor();
        this.adapterWorker = new AdapterWorker();
        this.deliveryWorker = new DeliveryWorker();
    }

    /**
     * Synchronous API compatibility: the caller waits for serialized capability preflight,
     * while the actor remains free to process cancellation, deadlines and callback results.
     */
    @Override public StartResult start(RuntimeRequest req, SurfaceHandle newSurface, RuntimeEventSink eventSink) {
        if (Thread.currentThread().isInterrupted())
            return StartResult.rejected(error(RuntimeError.Code.ADAPTER_FAILURE, true,
                    "start interrupted before admission"));
        CallOutcome<StartAdmission> admission;
        try {
            admission = actor.callPreservingInterruption(() -> {
                if (shutdownRequested.get()) return new StartAdmission(null,
                        StartResult.rejected(error(RuntimeError.Code.SESSION_BUSY, true, "coordinator is shutting down")));
                if (req == null || newSurface == null || eventSink == null)
                    return new StartAdmission(null, StartResult.rejected(
                            error(RuntimeError.Code.INVALID_REQUEST, false, "request, surface, and sink are required")));
                if (state != State.APP_READY || session != null || adapterBusy || preflightTicket != null)
                    return new StartAdmission(null, StartResult.rejected(
                            error(RuntimeError.Code.SESSION_BUSY, true, "runtime session is already leased")));
                if (lifecycleReservationsHeld + LIFECYCLE_RESERVATIONS_PER_SESSION > GLOBAL_LIFECYCLE_RESERVATIONS)
                    return new StartAdmission(null, StartResult.rejected(
                            error(RuntimeError.Code.SESSION_BUSY, true, "lifecycle delivery is backpressured")));
                ClockReading clockReading = readClock();
                if (!clockReading.available()) return new StartAdmission(null,
                        StartResult.rejected(clockFailure()));
                long now = clockReading.nanos();
                try { Math.addExact(now, req.startupTimeoutNanos()); }
                catch (ArithmeticException ex) { return new StartAdmission(null, StartResult.rejected(
                        error(RuntimeError.Code.INVALID_REQUEST, false, "startup deadline overflow"))); }
                PreflightTicket ticket = new PreflightTicket();
                preflightTicket = ticket;
                adapterBusy = true;
                if (!adapterWorker.offer(() -> {
                    RuntimeCapabilities value = null;
                    RuntimeError failure = null;
                    try { value = Objects.requireNonNull(adapter.supportedCapabilities(), "adapter capabilities"); }
                    catch (Throwable ex) { failure = error(RuntimeError.Code.ADAPTER_FAILURE, true, "capability preflight failed"); }
                    RuntimeCapabilities caps = value;
                    RuntimeError err = failure;
                    actor.postControlBlocking(() -> finishPreflight(ticket, req, newSurface, eventSink, caps, err));
                })) {
                    adapterBusy = false;
                    preflightTicket = null;
                    StartResult rejected = StartResult.rejected(
                            error(RuntimeError.Code.ADAPTER_FAILURE, true, "adapter dispatcher is full"));
                    ticket.settle(rejected);
                    return new StartAdmission(null, rejected);
                }
                return new StartAdmission(ticket, null);
            });
        } catch (RuntimeException ex) {
            return StartResult.rejected(error(RuntimeError.Code.ADAPTER_FAILURE, true, "coordinator command rejected"));
        }
        if (admission.interrupted()) Thread.currentThread().interrupt();
        if (admission.value().ticket() == null) return admission.value().immediate();
        return awaitPreflight(admission.value().ticket(), admission.interrupted());
    }

    private StartResult awaitPreflight(PreflightTicket ticket, boolean interruptedBeforeWait) {
        boolean interrupted = interruptedBeforeWait || Thread.interrupted();
        if (interrupted && ticket.cancelForInterruptedCaller()) {
            StartResult rejected = StartResult.rejected(error(RuntimeError.Code.ADAPTER_FAILURE, true,
                    "start interrupted while awaiting preflight"));
            ticket.settle(rejected);
            Thread.currentThread().interrupt();
            return rejected;
        }
        try {
            for (;;) {
                try {
                    StartResult result = ticket.result.get();
                    if (interrupted) Thread.currentThread().interrupt();
                    return result;
                } catch (InterruptedException ex) {
                    interrupted = true;
                    if (ticket.cancelForInterruptedCaller()) {
                        StartResult rejected = StartResult.rejected(error(RuntimeError.Code.ADAPTER_FAILURE, true,
                                "start interrupted while awaiting preflight"));
                        ticket.settle(rejected);
                        Thread.currentThread().interrupt();
                        return rejected;
                    }
                } catch (ExecutionException ex) {
                    if (interrupted) Thread.currentThread().interrupt();
                    return StartResult.rejected(error(RuntimeError.Code.ADAPTER_FAILURE, true,
                            "preflight completion failed"));
                }
            }
        } finally {
            if (interrupted && !Thread.currentThread().isInterrupted()) Thread.currentThread().interrupt();
        }
    }

    private void finishPreflight(PreflightTicket ticket, RuntimeRequest req, SurfaceHandle newSurface, RuntimeEventSink eventSink,
                                 RuntimeCapabilities capabilities, RuntimeError failure) {
        adapterBusy = false;
        if (preflightTicket != ticket) return;
        if (!ticket.claimCompletion()) {
            preflightTicket = null;
            if (preflightSettledForTest != null) preflightSettledForTest.run();
            if (shutdownRequested.get()) beginWorkerShutdownIfIdle();
            return;
        }
        StartResult outcome = null;
        RuntimeSession sessionBefore = session;
        try {
            if (afterPreflightCompletionClaimForTest != null) afterPreflightCompletionClaimForTest.run();
            outcome = completePreflight(ticket, req, newSurface, eventSink, capabilities, failure);
        } catch (Throwable ex) {
            if (session != null && session != sessionBefore) {
                RuntimeSession accepted = session;
                try { beginTermination(State.FAILED, error(RuntimeError.Code.ADAPTER_FAILURE, true,
                        "preflight completion failed after session allocation")); }
                catch (Throwable ignored) { /* result is still settled as accepted; ownership remains fail-closed */ }
                outcome = StartResult.accepted(accepted);
            } else {
                outcome = StartResult.rejected(error(RuntimeError.Code.ADAPTER_FAILURE, true,
                        "preflight completion failed"));
            }
        } finally {
            preflightTicket = null;
            if (outcome == null) outcome = StartResult.rejected(error(RuntimeError.Code.ADAPTER_FAILURE, true,
                    "preflight completion produced no result"));
            ticket.settle(outcome);
            if (preflightSettledForTest != null) preflightSettledForTest.run();
            if (shutdownRequested.get() && session == null) beginWorkerShutdownIfIdle();
            pumpDelivery();
        }
    }

    private StartResult completePreflight(PreflightTicket ticket, RuntimeRequest req, SurfaceHandle newSurface,
                                          RuntimeEventSink eventSink, RuntimeCapabilities capabilities,
                                          RuntimeError failure) {
        if (shutdownRequested.get())
            return StartResult.rejected(error(RuntimeError.Code.SESSION_BUSY, true, "coordinator is shutting down"));
        if (failure != null || capabilities == null)
            return StartResult.rejected(failure != null ? failure
                    : error(RuntimeError.Code.ADAPTER_FAILURE, true, "capability preflight failed"));
        if (!capabilities.supports(req.requiredCapabilities()))
            return StartResult.rejected(error(RuntimeError.Code.UNSUPPORTED_CAPABILITY, false,
                    "adapter does not support all requested capabilities"));

        long now;
        long startupDeadline;
        ClockReading clockReading = readClock();
        if (!clockReading.available()) return StartResult.rejected(clockFailure());
        try {
            now = clockReading.nanos();
            startupDeadline = Math.addExact(now, req.startupTimeoutNanos());
        } catch (ArithmeticException ex) {
            return StartResult.rejected(error(RuntimeError.Code.INVALID_REQUEST, false, "startup deadline overflow"));
        }

        RuntimeSession accepted = new RuntimeSession(++nextSessionId, ++nextGeneration);
        session = accepted;
        orderedCallbacks.clear();
        request = req;
        surface = newSurface;
        sink = eventSink;
        supported = capabilities;
        lifecycleReservationsHeld += LIFECYCLE_RESERVATIONS_PER_SESSION;
        lifecycleReservedByGeneration.put(accepted.generation(), LIFECYCLE_RESERVATIONS_PER_SESSION);
        lifecycleDeliveredByGeneration.put(accepted.generation(), 0);
        state = State.STARTING;
        terminalOutcome = null;
        lastError = null;
        cleanupError = null;
        declared = null;
        callbacksValid = true;
        releaseReturned = false;
        stopInvoked = false;
        stopCompleted = false;
        releaseInvoked = false;
        releaseCompleted = false;
        lastAdapterSequence = 0;
        coordinatorSequence = 0;
        lastObservationTime = -1;
        lastInputSequence = 0;
        lastActionSequence = 0;
        lastInputTime = -1;
        lastActionTime = -1;
        sessionStartTime = now;
        activePhase = Phase.STARTUP;
        StartGate gate = new StartGate();
        startGate = gate;
        enqueueOptional(RuntimeEvent.state(RuntimeEvent.Type.STATE_CHANGED, State.STARTING,
                accepted, ++coordinatorSequence, Math.max(0, now), null), "state");
        installDeadline(Phase.STARTUP, startupDeadline, RuntimeError.Code.STARTUP_TIMEOUT);
        if (!matches(accepted))
            return StartResult.rejected(lastError != null ? lastError
                    : error(RuntimeError.Code.ADAPTER_FAILURE, true, "startup could not be scheduled"));
        if (!adapterWorker.offer(() -> {
            if (!gate.enter()) {
                actor.postControlBlocking(() -> onStartSkipped(accepted));
                return;
            }
            try {
                if (afterClaimForTest != null) afterClaimForTest.run();
                adapter.start(accepted, req, newSurface,
                        event -> actor.postCallbackBlocking(() -> onAdapterEvent(accepted, event)));
            } catch (Throwable ex) {
                actor.postControlBlocking(() -> failCurrent(accepted,
                        RuntimeError.Code.START_FAILURE, "adapter start failed"));
            }
        })) {
            beginTermination(State.FAILED, error(RuntimeError.Code.ADAPTER_FAILURE, true, "adapter dispatcher is full"));
        }
        return StartResult.accepted(accepted);
    }

    private final class StartGate {
        private int status; // 0 queued, 1 entered, 2 canceled
        synchronized boolean enter() { if (status != 0) return false; status = 1;  return true; }
        synchronized boolean cancelIfQueued() { if (status != 0) return false; status = 2; return true; }
    }
    private StartGate startGate;
    volatile Runnable sessionReleasedForTest;
    volatile Runnable outboxDrainedForTest;
    volatile Runnable deliveryFailedForTest;
    volatile Runnable afterClaimForTest;
    volatile Runnable beforeActorExitForTest;
    List<Thread> workersForTest() { return List.of(actor.thread, adapterWorker.thread, deliveryWorker.thread); }
    void fillControlForTest() {
        for (int i = 0; i < ACTOR_CONTROL_CAPACITY - 2; i++) actor.postControlBlocking(() -> {});
    }
    void postControlForTest(Runnable task) { actor.postControlBlocking(task); }
    <T> T callControlForTest(Callable<T> task) { return actor.callControl(task); }
    void awaitQueuedRequestForTest() throws InterruptedException {
        synchronized (actor) { while (actor.normal.isEmpty()) actor.wait(); }
    }

    private void onStartSkipped(RuntimeSession target) {
        if (matches(target) && state == State.STOPPING) {
            stopCompleted = true;
            releaseCompleted = true;
            finishSession();
        }
    }

    private void installEventDeadline(Phase phase, long observedAt, long duration, RuntimeError.Code code) {
        try { installDeadline(phase, Math.addExact(observedAt, duration), code); }
        catch (ArithmeticException ex) { failCurrent(session, RuntimeError.Code.ADAPTER_FAILURE, "runtime phase deadline overflow"); }
    }

    @Override public void cancel(RuntimeSession requested) { endSession(requested, State.CANCELLED, null); }
    @Override public void stop(RuntimeSession requested) { endSession(requested, State.STOPPED, null); }

    private void endSession(RuntimeSession requested, State outcome, RuntimeError reason) {
        actor.postTerminal(requested, () -> {
            if (!matches(requested) || state == State.APP_READY) return;
            beginTermination(outcome, reason);
        });
    }

    @Override public InputResult submitInput(RuntimeSession requested, InputFrame frame) {
        try {
            return actor.call(() -> {
                if (!matches(requested) || frame == null || !requested.equals(frame.session()) || state != State.GAMEPLAY_READY)
                    return InputResult.rejected(error(RuntimeError.Code.STALE_SESSION, false, "input does not belong to a ready session"));
                if (frame.sequence() <= lastInputSequence)
                    return InputResult.rejected(error(RuntimeError.Code.INVALID_COMMAND_SEQUENCE, false, "input sequence must increase"));
                if (frame.timestampNanos() < lastInputTime || frame.timestampNanos() < sessionStartTime)
                    return InputResult.rejected(error(RuntimeError.Code.INVALID_INPUT, false, "input timestamp is outside the active session timeline"));
                if (declared == null || !declared.features().contains(RuntimeCapabilities.Feature.MOVEMENT_INPUT)
                        || (!declared.features().contains(RuntimeCapabilities.Feature.CAMERA_LOOK_INPUT)
                        && (frame.lookYaw() != 0 || frame.lookPitch() != 0))
                        || (frame.sprint() && !declared.features().contains(RuntimeCapabilities.Feature.SPRINT))
                        || (frame.jump() && !declared.features().contains(RuntimeCapabilities.Feature.JUMP)))
                    return InputResult.rejected(error(RuntimeError.Code.UNSUPPORTED_CAPABILITY, false, "input feature is unsupported"));
                lastInputSequence = frame.sequence();
                lastInputTime = frame.timestampNanos();
                latestInput = frame;
                if (!inputDrainQueued) {
                    inputDrainQueued = true;
                    scheduleInputDrain(requested);
                }
                return InputResult.accepted();
            });
        } catch (RuntimeException ex) {
            return InputResult.rejected(error(RuntimeError.Code.SESSION_BUSY, true, "coordinator command queue is full"));
        }
    }

    private void scheduleInputDrain(RuntimeSession target) {
        if (!adapterWorker.offer(() -> {
            InputFrame frame = actor.callControl(() -> {
                if (!matches(target) || state != State.GAMEPLAY_READY) { latestInput = null; inputDrainQueued = false; return null; }
                InputFrame value = latestInput;
                latestInput = null;
                return value;
            });
            if (frame != null) {
                try { adapter.submitInput(target, frame); }
                catch (Throwable ex) { actor.postControlBlocking(() -> failCurrent(target, RuntimeError.Code.ADAPTER_FAILURE, "adapter input failed")); }
            }
            actor.postControlBlocking(() -> {
                inputDrainQueued = false;
                if (latestInput != null && matches(target) && state == State.GAMEPLAY_READY) {
                    inputDrainQueued = true;
                    scheduleInputDrain(target);
                }
            });
        })) {
            inputDrainQueued = false;
            latestInput = null;
        }
    }

    @Override public ActionResult requestAction(RuntimeSession requested, RuntimeAction action) {
        try {
            return actor.call(() -> requestActionOnActor(requested, action));
        } catch (RuntimeException ex) {
            return ActionResult.rejected(action, CommandStatus.REJECTED,
                    error(RuntimeError.Code.SESSION_BUSY, true, "coordinator command queue is full"));
        }
    }

    private ActionResult requestActionOnActor(RuntimeSession requested, RuntimeAction action) {
        if (action == null) return new ActionResult(CommandStatus.REJECTED, "invalid", 1,
                error(RuntimeError.Code.INVALID_REQUEST, false, "action is required"));
        if (!matches(requested) || !requested.equals(action.session()) || state != State.GAMEPLAY_READY)
            return ActionResult.rejected(action, CommandStatus.REJECTED,
                    error(RuntimeError.Code.STALE_SESSION, false, "action does not belong to a ready session"));
        if (action.sequence() <= lastActionSequence || action.sequence() <= 0)
            return ActionResult.rejected(action, CommandStatus.REJECTED,
                    error(RuntimeError.Code.INVALID_COMMAND_SEQUENCE, false, "action sequence must increase"));
        String expectedId = actionIdFor(requested, action.sequence());
        if (!expectedId.equals(action.actionId()))
            return ActionResult.rejected(action, CommandStatus.REJECTED,
                    error(RuntimeError.Code.INVALID_REQUEST, false, "action identifier is not coordinator-issued"));
        if (actionCredits >= ACTION_CAPACITY || outbox.size() >= OUTBOX_CAPACITY)
            return ActionResult.rejected(action, CommandStatus.REJECTED,
                    error(RuntimeError.Code.SESSION_BUSY, true, "action result delivery is backpressured"));
        if (!actionSupported(action))
            return ActionResult.rejected(action, CommandStatus.UNSUPPORTED,
                    error(RuntimeError.Code.UNSUPPORTED_ACTION, false, "action is unsupported"));
        ClockReading actionTime = readClock();
        if (!actionTime.available()) {
            RuntimeError failure = clockFailure();
            failCurrent(requested, RuntimeError.Code.ADAPTER_FAILURE, failure.diagnostic());
            return ActionResult.rejected(action, CommandStatus.REJECTED, failure);
        }
        RuntimeAction dispatchAction = withId(action, expectedId);
        ActionKey key = new ActionKey(expectedId, action.sequence());
        pendingActions.put(key, new ActionEntry(action, dispatchAction));
        actionCredits++;
        lastActionSequence = action.sequence();
        lastActionTime = actionTime.nanos();
        if (!adapterWorker.offer(() -> {
            boolean stillValid = actor.callControl(() -> matches(requested) && callbacksValid
                    && state == State.GAMEPLAY_READY && pendingActions.containsKey(key));
            if (!stillValid) return;
            try { adapter.requestAction(requested, dispatchAction); }
            catch (Throwable ex) { actor.postControlBlocking(() -> {
                // Termination converts all outstanding reservations to cancellation results.
                failCurrent(requested, RuntimeError.Code.ADAPTER_FAILURE, "adapter action failed");
            }); }
        })) {
            pendingActions.remove(key);
            actionCredits--;
            return ActionResult.rejected(action, CommandStatus.REJECTED,
                    error(RuntimeError.Code.SESSION_BUSY, true, "adapter action lane is full"));
        }
        pumpDelivery();
        return ActionResult.accepted(dispatchAction);
    }

    private static String actionIdFor(RuntimeSession session, long sequence) {
        return "act-" + session.generation() + "-" + sequence;
    }
    private static RuntimeAction withId(RuntimeAction action, String id) {
        if (action instanceof RuntimeAction.Interact) return new RuntimeAction.Interact(id, action.session(), action.sequence());
        if (action instanceof RuntimeAction.EnterVehicle) return new RuntimeAction.EnterVehicle(id, action.session(), action.sequence());
        if (action instanceof RuntimeAction.ExitVehicle) return new RuntimeAction.ExitVehicle(id, action.session(), action.sequence());
        throw new IllegalArgumentException("unknown action type");
    }
    private boolean actionSupported(RuntimeAction action) {
        if (declared == null) return false;
        if (action instanceof RuntimeAction.Interact) return declared.features().contains(RuntimeCapabilities.Feature.INTERACTION);
        if (action instanceof RuntimeAction.EnterVehicle) return declared.features().contains(RuntimeCapabilities.Feature.VEHICLE_ENTER);
        return declared.features().contains(RuntimeCapabilities.Feature.VEHICLE_EXIT);
    }

    private void onAdapterEvent(RuntimeSession origin, RuntimeEvent event) {
        if (event == null || !callbacksValid || !matches(origin) || !origin.equals(event.session())) {
            staleCallbacks++;
            return;
        }
        if (event.type() == RuntimeEvent.Type.GAMEPLAY_OBSERVATION && state != State.GAMEPLAY_READY) {
            optionalDrops++;
            return;
        }
        if (event.source() != RuntimeEvent.Source.ADAPTER) return;
        if (isLifecycle(event.type()) || event.type() == RuntimeEvent.Type.ACTION_OBSERVED
                || !orderedCallbacks.isEmpty() && event.type() == RuntimeEvent.Type.GAMEPLAY_OBSERVATION) {
            if (event.eventSequence() <= lastAdapterSequence || orderedCallbacks.containsKey(event.eventSequence())) {
                failCurrent(session, RuntimeError.Code.INVALID_EVENT_ORDER, "duplicate or stale adapter callback");
                return;
            }
            if (orderedCallbacks.size() >= CALLBACK_REORDER_CAPACITY) {
                if (event.type() == RuntimeEvent.Type.GAMEPLAY_OBSERVATION) { optionalDrops++; return; }
                failCurrent(session, RuntimeError.Code.ADAPTER_FAILURE, "bounded callback ingress is full");
                return;
            }
            orderedCallbacks.put(event.eventSequence(), event);
            drainOrderedCallbacks();
            pumpDelivery();
            return;
        }
        processOrderedEvent(event);
        pumpDelivery();
    }

    private static boolean isLifecycle(RuntimeEvent.Type type) {
        return type == RuntimeEvent.Type.RUNTIME_LOADED || type == RuntimeEvent.Type.INITIALIZED
                || type == RuntimeEvent.Type.FIRST_FRAME_PRESENTED;
    }

    private void drainOrderedCallbacks() {
        while (!orderedCallbacks.isEmpty() && callbacksValid) {
            Map.Entry<Long, RuntimeEvent> first = orderedCallbacks.firstEntry();
            RuntimeEvent event = first.getValue();
            RuntimeEvent.Type expected = switch (state) {
                case STARTING -> RuntimeEvent.Type.RUNTIME_LOADED;
                case RUNTIME_LOADED -> RuntimeEvent.Type.INITIALIZED;
                case INITIALIZED -> RuntimeEvent.Type.FIRST_FRAME_PRESENTED;
                default -> null;
            };
            if (isLifecycle(event.type()) && event.type() != expected) {
                if (expected == null) {
                    orderedCallbacks.pollFirstEntry();
                    failCurrent(session, RuntimeError.Code.INVALID_EVENT_ORDER, "duplicate lifecycle milestone");
                } else if (event.eventSequence() - lastAdapterSequence <= 1) {
                    orderedCallbacks.pollFirstEntry();
                    failCurrent(session, RuntimeError.Code.INVALID_EVENT_ORDER, "lifecycle milestone violates sequence order");
                }
                return;
            }
            orderedCallbacks.pollFirstEntry();
            processOrderedEvent(event);
        }
    }

    private void processOrderedEvent(RuntimeEvent event) {
        if (event.eventSequence() <= lastAdapterSequence || event.observedAtNanos() < lastObservationTime) {
            failCurrent(session, RuntimeError.Code.INVALID_EVENT_ORDER, "adapter event sequence or timestamp regressed");
            return;
        }
        if (event.observedAtNanos() < sessionStartTime) {
            failCurrent(session, RuntimeError.Code.INVALID_EVENT_ORDER, "adapter event predates session");
            return;
        }
        Phase milestonePhase = lifecyclePhaseForCurrentState(event.type());
        if (milestonePhase != null && event.observedAtNanos() > activeDeadline) {
            beginTermination(State.TIMED_OUT, error(timeoutCode(milestonePhase), true,
                    "runtime phase deadline exceeded"));
            return;
        }
        ClockReading lifecycleTime = null;
        if (isLifecycle(event.type())) {
            lifecycleTime = readClock();
            if (!lifecycleTime.available()) {
                failCurrent(session, RuntimeError.Code.ADAPTER_FAILURE, clockFailure().diagnostic());
                return;
            }
        }
        lastAdapterSequence = event.eventSequence();
        lastObservationTime = event.observedAtNanos();
        switch (event.type()) {
            case RUNTIME_LOADED -> {
                if (state != State.STARTING) { invalidOrder(); return; }
                if (!enqueueRequired(event, false)) { failCurrent(session, RuntimeError.Code.ADAPTER_FAILURE, "lifecycle reservation unavailable"); return; }
                state = State.RUNTIME_LOADED;
                enqueueOptional(RuntimeEvent.state(RuntimeEvent.Type.STATE_CHANGED, state, session,
                        ++coordinatorSequence, Math.max(0, lifecycleTime.nanos()), null), "state");
                installEventDeadline(Phase.INITIALIZATION, event.observedAtNanos(), request.initializationTimeoutNanos(),
                        RuntimeError.Code.INITIALIZATION_TIMEOUT);
            }
            case INITIALIZED -> {
                if (state != State.RUNTIME_LOADED || event.capabilities() == null) { invalidOrder(); return; }
                SetCheck check = capabilityCheck(event.capabilities());
                if (!check.allowed) { failCurrent(session, RuntimeError.Code.CAPABILITY_DENIED, "runtime capability declaration is invalid"); return; }
                if (!enqueueRequired(event, false)) { failCurrent(session, RuntimeError.Code.ADAPTER_FAILURE, "lifecycle reservation unavailable"); return; }
                declared = event.capabilities();
                state = State.INITIALIZED;
                enqueueOptional(RuntimeEvent.state(RuntimeEvent.Type.STATE_CHANGED, state, session,
                        ++coordinatorSequence, Math.max(0, lifecycleTime.nanos()), null), "state");
                installEventDeadline(Phase.FIRST_FRAME, event.observedAtNanos(), request.firstFrameTimeoutNanos(),
                        RuntimeError.Code.FIRST_FRAME_TIMEOUT);
            }
            case FIRST_FRAME_PRESENTED -> {
                if (state != State.INITIALIZED) { invalidOrder(); return; }
                if (!enqueueRequired(event, false)) { failCurrent(session, RuntimeError.Code.ADAPTER_FAILURE, "lifecycle reservation unavailable"); return; }
                cancelTimer();
                state = State.FIRST_FRAME_PRESENTED;
                enqueueOptional(RuntimeEvent.state(RuntimeEvent.Type.STATE_CHANGED, state, session,
                        ++coordinatorSequence, Math.max(0, lifecycleTime.nanos()), null), "state");
                state = State.GAMEPLAY_READY;
                enqueueOptional(RuntimeEvent.state(RuntimeEvent.Type.GAMEPLAY_READY, state, session,
                        ++coordinatorSequence, Math.max(0, lifecycleTime.nanos()), null), "ready");
            }
            case ACTION_OBSERVED -> observeAction(event);
            case SURFACE_LOST -> beginTermination(State.FAILED,
                    error(RuntimeError.Code.SURFACE_LOST, true, "runtime surface was lost"));
            case RUNTIME_FAILED -> beginTermination(State.FAILED, event.error());
            case GAMEPLAY_OBSERVATION -> enqueueOptional(event, "gameplay-" + (event.eventSequence() & 7));
            case STATE_CHANGED, GAMEPLAY_READY -> { }
        }
    }

    private Phase lifecyclePhaseForCurrentState(RuntimeEvent.Type type) {
        return switch (state) {
            case STARTING -> type == RuntimeEvent.Type.RUNTIME_LOADED ? Phase.STARTUP : null;
            case RUNTIME_LOADED -> type == RuntimeEvent.Type.INITIALIZED ? Phase.INITIALIZATION : null;
            case INITIALIZED -> type == RuntimeEvent.Type.FIRST_FRAME_PRESENTED ? Phase.FIRST_FRAME : null;
            default -> null;
        };
    }
    private static RuntimeError.Code timeoutCode(Phase phase) {
        return switch (phase) {
            case STARTUP -> RuntimeError.Code.STARTUP_TIMEOUT;
            case INITIALIZATION -> RuntimeError.Code.INITIALIZATION_TIMEOUT;
            case FIRST_FRAME -> RuntimeError.Code.FIRST_FRAME_TIMEOUT;
        };
    }

    private record SetCheck(boolean allowed) { }
    private SetCheck capabilityCheck(RuntimeCapabilities value) {
        return new SetCheck(supported != null && supported.features().containsAll(value.features())
                && value.features().containsAll(request.requiredCapabilities()));
    }
    private void observeAction(RuntimeEvent event) {
        ActionKey key = new ActionKey(event.actionId(), event.actionSequence());
        ActionEntry entry = pendingActions.get(key);
        if (entry == null || event.observedAtNanos() < sessionStartTime) {
            failCurrent(session, RuntimeError.Code.INVALID_EVENT_ORDER, "unmatched or stale action observation");
            return;
        }
        pendingActions.remove(key);
        RuntimeEvent safe = RuntimeEvent.adapter(RuntimeEvent.Type.ACTION_OBSERVED, session,
                event.eventSequence(), event.observedAtNanos(), null, entry.dispatchAction().actionId(),
                event.actionSequence(), null);
        outbox.addLast(new Delivery(sink, safe, Reservation.ACTION, session.generation(), false, null));
    }
    private void invalidOrder() { failCurrent(session, RuntimeError.Code.INVALID_EVENT_ORDER, "adapter lifecycle event arrived out of order"); }

    private boolean enqueueRequired(RuntimeEvent event, boolean terminal) {
        if (outbox.size() >= OUTBOX_CAPACITY || lifecycleReservationsHeld <= 0) return false;
        outbox.addLast(new Delivery(sink, event, Reservation.LIFECYCLE, session.generation(), terminal, null));
        return true;
    }
    private void enqueueOptional(RuntimeEvent event, String key) {
        Delivery old = optionalByKey.get(key);
        if (old != null) {
            boolean inFlight = (deliveryInFlight || deliveryPaused) && outbox.peekFirst() == old;
            if (!inFlight) {
                optionalByKey.remove(key);
                outbox.remove(old);
                optionalDrops++;
            }
        }
        long optionalEntries = outbox.stream().filter(item -> item.reservation() == Reservation.OPTIONAL).count();
        if (optionalEntries >= OPTIONAL_CAPACITY || outbox.size() >= OUTBOX_CAPACITY) {
            optionalDrops++;
            return;
        }
        Delivery item = new Delivery(sink, event, Reservation.OPTIONAL, session == null ? 0 : session.generation(), false, key);
        optionalByKey.put(key, item);
        outbox.addLast(item);
    }

    private void failCurrent(RuntimeSession target, RuntimeError.Code code, String diagnostic) {
        if (!matches(target) || terminalOutcome != null) return;
        beginTermination(State.FAILED, error(code, code != RuntimeError.Code.INVALID_EVENT_ORDER, diagnostic));
    }

    private void beginTermination(State outcome, RuntimeError reason) {
        if (session == null || terminalOutcome != null) return;
        terminalOutcome = outcome;
        lastTerminalOutcome = outcome;
        lastError = reason;
        callbacksValid = false;
        cancelTimer();
        latestInput = null;
        inputDrainQueued = false;
        for (ActionKey key : pendingActions.keySet()) {
            RuntimeEvent cancelled = new RuntimeEvent(RuntimeEvent.Source.COORDINATOR,
                    RuntimeEvent.Type.ACTION_CANCELLED, session, ++coordinatorSequence,
                    terminalTimestamp(), null, null, null, key.sequence(), null);
            outbox.addLast(new Delivery(sink, cancelled, Reservation.ACTION, session.generation(), false, null));
        }
        pendingActions.clear();
        orderedCallbacks.clear();

        state = State.STOPPING;
        enqueueOptional(RuntimeEvent.state(RuntimeEvent.Type.STATE_CHANGED, State.STOPPING,
                session, ++coordinatorSequence, terminalTimestamp(), reason), "state");
        if (startGate.cancelIfQueued()) {
            finishSession();
            return;
        }
        if (!stopInvoked) {
            stopInvoked = true;
            RuntimeSession target = session;
            adapterWorker.offerControl(() -> {
                try { adapter.stop(target, failure -> actor.postCallbackBlocking(() -> onStopComplete(target, failure))); }
                catch (Throwable ex) { actor.postControlBlocking(() -> onStopComplete(target,
                        error(RuntimeError.Code.CLEANUP_FAILURE, false, "adapter stop failed"))); }
            });
        }
        pumpDelivery();
    }

    private void onStopComplete(RuntimeSession target, RuntimeError failure) {
        if (!matches(target) || state != State.STOPPING || stopCompleted) return;
        stopCompleted = true;
        recordCleanupFailure(failure);
        if (!releaseInvoked) {
            releaseInvoked = true;
            adapterWorker.offerControl(() -> {
                try { adapter.release(target, problem -> actor.postCallbackBlocking(() -> onReleaseComplete(target, problem))); }
                catch (Throwable ex) { actor.postControlBlocking(() -> onReleaseComplete(target,
                        error(RuntimeError.Code.CLEANUP_FAILURE, false, "adapter release failed"))); }
                finally {
                    actor.postControlBlocking(() -> {
                        if (!matches(target)) return;
                        releaseReturned = true;
                        if (releaseReturnedForTest != null) releaseReturnedForTest.run();
                        if (releaseCompleted) finishSession();
                    });
                }
            });
        }
    }
    private void onReleaseComplete(RuntimeSession target, RuntimeError failure) {
        if (!matches(target) || state != State.STOPPING || !stopCompleted || releaseCompleted) return;
        releaseCompleted = true;
        recordCleanupFailure(failure);
        if (releaseReturned) finishSession();
    }
    private void recordCleanupFailure(RuntimeError failure) {
        if (failure == null) return;
        cleanupError = error(RuntimeError.Code.CLEANUP_FAILURE, false, failure.diagnostic());
    }
    private void finishSession() {
        if (session == null) return;
        cancelTimer();
        State terminal = terminalOutcome == null ? State.FAILED : terminalOutcome;
        RuntimeError report = cleanupError != null ? cleanupError : lastError;
        RuntimeEvent terminalEvent = RuntimeEvent.state(RuntimeEvent.Type.STATE_CHANGED, terminal,
                session, ++coordinatorSequence, terminalTimestamp(), report);
        if (!enqueueRequired(terminalEvent, true)) {
            // Capacity was reserved on admission; failure here is an invariant violation.
            deliveryPaused = true;
            return;
        }
        state = terminal;
        enqueueOptional(RuntimeEvent.state(RuntimeEvent.Type.STATE_CHANGED, State.APP_READY,
                session, ++coordinatorSequence, terminalTimestamp(), report), "state");
        state = State.APP_READY;
        session = null;
        if (sessionReleasedForTest != null) sessionReleasedForTest.run();
        request = null;
        surface = null;
        sink = null;
        supported = null;
        declared = null;
        callbacksValid = false;
        startGate = null;
        pendingActions.clear();
        latestInput = null;
        inputDrainQueued = false;
        pumpDelivery();
        beginWorkerShutdownIfIdle();
    }

    private void installDeadline(Phase phase, long deadline, RuntimeError.Code timeoutCode) {
        cancelTimer();
        TimerTicket ticket = new TimerTicket(phase, deadline, timeoutCode, session);
        timer = ticket;
        activePhase = phase;
        activeDeadline = deadline;
        scheduleTimerWake(ticket, deadline);
    }
    private void scheduleTimerWake(TimerTicket ticket, long wakeAt) {
        ticket.wakeAt = wakeAt;
        try {
            Cancellable handle = scheduler.scheduleAt(wakeAt, () -> {
                ticket.fired.set(true);
                if (ticket.callbackQueued.compareAndSet(false, true))
                    actor.signalDeadline(ticket);
            });
            if (handle == null) { failCurrent(session, RuntimeError.Code.ADAPTER_FAILURE, "scheduler returned no cancellation handle"); return; }
            ticket.handle = handle;
            if (ticket.fired.get()) safeCancel(handle);
        } catch (Throwable ex) {
            failCurrent(session, RuntimeError.Code.ADAPTER_FAILURE, "scheduler failed to install deadline");
        }
    }
    private void fireTimer(TimerTicket ticket) {
        if (ticket.cancelled.get() || timer != ticket || !matches(ticket.session) || !callbacksValid) return;
        ClockReading clockReading = readClock();
        if (!clockReading.available()) {
            failCurrent(ticket.session, RuntimeError.Code.ADAPTER_FAILURE, clockFailure().diagnostic());
            return;
        }
        long now = clockReading.nanos();
        if (now < ticket.wakeAt) {
            failCurrent(ticket.session, RuntimeError.Code.ADAPTER_FAILURE, "scheduler fired before deadline");
        } else if (now == ticket.deadline) {
            try {
                ticket.fired.set(false);
                ticket.callbackQueued.set(false);
                scheduleTimerWake(ticket, Math.addExact(ticket.deadline, 1));
            } catch (ArithmeticException ex) {
                failCurrent(ticket.session, RuntimeError.Code.ADAPTER_FAILURE, "deadline boundary overflow");
            }
        } else if (activePhase == ticket.phase && phaseMatches(ticket.phase)) {
            beginTermination(State.TIMED_OUT, error(ticket.code, true, "runtime phase deadline exceeded"));
        }
    }
    private boolean phaseMatches(Phase phase) {
        return switch (phase) {
            case STARTUP -> state == State.STARTING;
            case INITIALIZATION -> state == State.RUNTIME_LOADED;
            case FIRST_FRAME -> state == State.INITIALIZED;
        };
    }
    private void cancelTimer() {
        TimerTicket old = timer;
        timer = null;
        if (old == null) return;
        old.cancelled.set(true);
        if (old.handle != null) safeCancel(old.handle);
    }
    private static void safeCancel(Cancellable handle) { try { handle.cancel(); } catch (RuntimeException ignored) { } }
    private final class TimerTicket {
        final Phase phase; final long deadline; final RuntimeError.Code code; final RuntimeSession session;
        final AtomicBoolean cancelled = new AtomicBoolean(); final AtomicBoolean fired = new AtomicBoolean();
        final AtomicBoolean callbackQueued = new AtomicBoolean();
        volatile Cancellable handle;
        volatile long wakeAt;
        TimerTicket(Phase phase, long deadline, RuntimeError.Code code, RuntimeSession session) {
            this.phase = phase; this.deadline = deadline; this.code = code; this.session = session;
        }
    }

    private void pumpDelivery() {
        if (deliveryInFlight || deliveryPaused || outbox.isEmpty()) {
            maybeShutdownWorkers();
            return;
        }
        Delivery next = outbox.peekFirst();
        deliveryInFlight = true;
        if (!deliveryWorker.offer(() -> {
            Throwable failure = null;
            try { next.sink().onEvent(next.event()); } catch (Throwable ex) { failure = ex; }
            Throwable result = failure;
            actor.postControlBlocking(() -> onDeliveryComplete(next, result));
        })) {
            deliveryInFlight = false;
            deliveryPaused = true;
        }
    }
    private void onDeliveryComplete(Delivery delivered, Throwable failure) {
        deliveryInFlight = false;
        if (failure != null) {
            deliveryPaused = true;
            if (deliveryFailedForTest != null) deliveryFailedForTest.run();
            return;
        }
        if (outbox.peekFirst() != delivered) {
            deliveryPaused = true;
            return;
        }
        outbox.removeFirst();
        if (delivered.reservation() == Reservation.LIFECYCLE) {
            lifecycleReservationsHeld = Math.max(0, lifecycleReservationsHeld - 1);
            long generation = delivered.generation();
            lifecycleReservedByGeneration.computeIfPresent(generation, (ignored, value) -> Math.max(0, value - 1));
            lifecycleDeliveredByGeneration.merge(generation, 1, Integer::sum);
            if (delivered.terminal()) {
                int unused = lifecycleReservedByGeneration.getOrDefault(generation, 0);
                lifecycleReservationsHeld = Math.max(0, lifecycleReservationsHeld - unused);
                lifecycleReservedByGeneration.remove(generation);
                lifecycleDeliveredByGeneration.remove(generation);
            }
        } else if (delivered.reservation() == Reservation.ACTION) {
            actionCredits = Math.max(0, actionCredits - 1);
        } else {
            if (delivered.optionalKey() != null && optionalByKey.get(delivered.optionalKey()) == delivered)
                optionalByKey.remove(delivered.optionalKey());
        }
        if (outbox.isEmpty() && outboxDrainedForTest != null) outboxDrainedForTest.run();
        pumpDelivery();
    }

    public boolean retryFailedEventDelivery() {
        try {
            return actor.call(() -> {
                if (!deliveryPaused || deliveryInFlight || outbox.isEmpty()) return false;
                deliveryPaused = false;
                pumpDelivery();
                return true;
            });
        } catch (RuntimeException ex) { return false; }
    }

    public CompletionStage<Void> shutdownAsync() {
        shutdownRequested.set(true);
        actor.requestShutdown(() -> {
            if (session != null) beginTermination(State.CANCELLED, null);
            else if (preflightTicket == null) beginWorkerShutdownIfIdle();
        });
        return shutdownView;
    }
    @Override public void close() { shutdownAsync(); }

    private void beginWorkerShutdownIfIdle() {
        if (!shutdownRequested.get() || session != null || preflightTicket != null || adapterBusy) return;
        adapterWorker.closeAfterDrain(() -> actor.postControlBlocking(() -> {
            adapterWorkerEnded = true;
            maybeShutdownWorkers();
        }));
    }
    private boolean adapterCloseRequested;
    private boolean deliveryCloseRequested;
    private void maybeShutdownWorkers() {
        if (!shutdownRequested.get() || session != null || preflightTicket != null || adapterBusy) return;
        if (!adapterCloseRequested) {
            adapterCloseRequested = true;
            adapterWorker.closeAfterDrain(() -> actor.postControlBlocking(() -> {
                adapterWorkerEnded = true;
                maybeShutdownWorkers();
            }));
        }
        if (!outbox.isEmpty() || deliveryInFlight || deliveryPaused) return;
        if (!deliveryCloseRequested) {
            deliveryCloseRequested = true;
            deliveryWorker.closeAfterDrain(() -> actor.postControlBlocking(() -> {
                deliveryWorkerEnded = true;
                maybeShutdownWorkers();
            }));
        }
        if (adapterWorkerEnded && deliveryWorkerEnded && !actorClosing) {
            actorClosing = true;
            if (beforeActorExitForTest != null) beforeActorExitForTest.run();
            actor.stopAfterCurrent();
            Thread observer = new Thread(() -> {
                for (Thread worker : List.of(adapterWorker.thread, deliveryWorker.thread, actor.thread)) {
                    for (;;) {
                        try { worker.join(); break; } catch (InterruptedException ignored) { /* keep ownership */ }
                    }
                }
                PROCESS_OWNER.set(false);
                shutdownCompletion.complete(null);
            }, "indoroleplay-runtime-termination");
            observer.setDaemon(true);
            observer.start();
        }
    }

    public long staleCallbackCount() { return staleCallbacks; }

    // Compatibility entry point. Dedicated threads now own all runtime dispatch.
    RuntimeLifecycleCoordinator(RuntimeAdapter adapter, MonotonicClock clock, Scheduler scheduler,
                                java.util.concurrent.Executor executor) {
        this(adapter, clock, scheduler);
    }

    @Override public State state() { return actor.call(() -> state); }
    @Override public RuntimeSession currentSession() { return actor.call(() -> session); }
    @Override public RuntimeError lastError() { return actor.call(() -> lastError != null ? lastError : cleanupError); }
    long optionalDropCountForTest() { return actor.call(() -> optionalDrops); }
    State lastTerminalOutcomeForTest() { return actor.call(() -> lastTerminalOutcome); }
    RuntimeSession sessionForTest() { return session; }
    int actionCreditsForTest() { return actor.call(() -> actionCredits); }
    long lastActionSequenceForTest() { return actor.call(() -> lastActionSequence); }
    RuntimeError cleanupErrorForTest() { return actor.call(() -> cleanupError); }
    int outboxSizeForTest() { return actor.call(outbox::size); }
    int lifecycleReservationsForTest() { return actor.call(() -> lifecycleReservationsHeld); }
    boolean actorThreadForTest() { return actor.isActorThread(); }

    private boolean matches(RuntimeSession candidate) { return candidate != null && candidate.equals(session); }
    private record ClockReading(boolean available, long nanos) { }
    private ClockReading readClock() {
        try {
            long value = clock.nowNanos();
            if (value < 0 || hasClockSample && value < lastClockNanos) return new ClockReading(false, 0);
            lastClockNanos = value;
            hasClockSample = true;
            return new ClockReading(true, value);
        } catch (Throwable ignored) {
            return new ClockReading(false, 0);
        }
    }
    /**
     * Terminal reporting never consults the injected clock again: it uses the last
     * successful nondecreasing sample, or zero if no sample was ever available.
     */
    private long terminalTimestamp() { return hasClockSample ? lastClockNanos : 0; }
    private RuntimeError clockFailure() {
        return error(RuntimeError.Code.ADAPTER_FAILURE, true, "monotonic clock failure");
    }
    private static RuntimeError error(RuntimeError.Code code, boolean retryable, String text) {
        return RuntimeError.of(code, retryable, text);
    }

    private final class SerialActor {
        private final Deque<Runnable> normal = new ArrayDeque<>();
        private record ActorItem(long sequence, Runnable task) { }
        private final Deque<ActorItem> control = new ArrayDeque<>();
        private final Thread thread;
        private boolean stopping;
        private Runnable shutdownSignal;
        private long shutdownSequence;
        private long commandSequence;
        SerialActor() {
            thread = new Thread(this::run, "indoroleplay-runtime-coordinator");
            thread.setDaemon(true);
            thread.start();
        }
        boolean isActorThread() { return Thread.currentThread() == thread; }
        <T> T call(Callable<T> task) {
            if (isActorThread()) {
                try { return task.call(); } catch (Exception ex) { throw new IllegalStateException(ex); }
            }
            FutureTask<T> future = new FutureTask<>(task);
            synchronized (this) {
                if (stopping || normal.size() >= ACTOR_ORDINARY_CAPACITY) throw new IllegalStateException("actor queue full");
                normal.addLast(future); notifyAll();
            }
            try { return future.get(); }
            catch (InterruptedException ex) { Thread.currentThread().interrupt(); throw new IllegalStateException(ex); }
            catch (ExecutionException ex) { if (ex.getCause() instanceof RuntimeException re) throw re; throw new IllegalStateException(ex.getCause()); }
        }
        <T> CallOutcome<T> callPreservingInterruption(Callable<T> task) {
            if (isActorThread()) {
                try { return new CallOutcome<>(task.call(), false); }
                catch (Exception ex) { throw new IllegalStateException(ex); }
            }
            FutureTask<T> future = new FutureTask<>(task);
            synchronized (this) {
                if (stopping || normal.size() >= ACTOR_ORDINARY_CAPACITY)
                    throw new IllegalStateException("actor queue full");
                normal.addLast(future);
                notifyAll();
            }
            boolean interrupted = false;
            try {
                for (;;) {
                    try { return new CallOutcome<>(future.get(), interrupted); }
                    catch (InterruptedException ex) { interrupted = true; }
                    catch (ExecutionException ex) {
                        if (ex.getCause() instanceof RuntimeException re) throw re;
                        throw new IllegalStateException(ex.getCause());
                    }
                }
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
        <T> T callControl(Callable<T> task) {
            if (isActorThread()) {
                try { return task.call(); } catch (Exception ex) { throw new IllegalStateException(ex); }
            }
            FutureTask<T> future = new FutureTask<>(task);
            postControlBlocking(future);
            boolean interrupted = Thread.interrupted();
            try {
                for (;;) {
                    try { return future.get(); }
                    catch (InterruptedException ex) { interrupted = true; }
                    catch (ExecutionException ex) { throw new IllegalStateException(ex.getCause()); }
                }
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
        void postControl(Runnable task) {
            synchronized (this) {
                if (stopping) return;
                if (control.size() >= ACTOR_CONTROL_CAPACITY - 2) return;
                control.addLast(new ActorItem(++commandSequence, task)); notifyAll();
            }
        }
        void postControlBlocking(Runnable task) {
            boolean interrupted = false;
            try {
                synchronized (this) {
                    boolean announcedWaiting = false;
                    while (!stopping && control.size() >= ACTOR_CONTROL_CAPACITY - 2) {
                        if (!announcedWaiting) {
                            announcedWaiting = true;
                            java.util.concurrent.CountDownLatch waiting = controlPostWaitingForTest;
                            if (waiting != null) waiting.countDown();
                        }
                        try { wait(); }
                        catch (InterruptedException ex) {
                            interrupted = true;
                            java.util.concurrent.CountDownLatch interruptedSignal = controlPostInterruptedForTest;
                            if (interruptedSignal != null) interruptedSignal.countDown();
                        }
                    }
                    if (stopping) {
                        if (task instanceof FutureTask<?> f) f.cancel(false);
                        return;
                    }
                    control.addLast(new ActorItem(++commandSequence, task));
                    notifyAll();
                }
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
        private final ActorItem[] deadlines = new ActorItem[PHASE_DEADLINE_SLOTS];
        synchronized void signalDeadline(TimerTicket ticket) {
            if (!stopping && !ticket.cancelled.get()) {
                deadlines[ticket.phase.ordinal()] = new ActorItem(++commandSequence, () -> fireTimer(ticket));
                notifyAll();
            }
        }
        private ActorItem oldestSignal() {
            ActorItem oldest = control.peekFirst();
            if (terminalSignal != null && (oldest == null || terminalSignal.sequence() < oldest.sequence())) oldest = terminalSignal;
            for (ActorItem item : deadlines)
                if (item != null && (oldest == null || item.sequence() < oldest.sequence())) oldest = item;
            return oldest;
        }
        private ActorItem terminalSignal;
        synchronized void postTerminal(RuntimeSession target, Runnable task) {
            if (!stopping && target != null && target.equals(session) && terminalSignal == null) {
                terminalSignal = new ActorItem(++commandSequence, task);
                notifyAll();
            }
        }
        void requestShutdown(Runnable task) {
            synchronized (this) {
                if (stopping) return;
                if (shutdownSignal == null) { shutdownSequence = ++commandSequence; shutdownSignal = task; }
                notifyAll();
            }
        }
        void postCallbackBlocking(Runnable task) { postControlBlocking(task); }
        void stopAfterCurrent() {
            synchronized (this) { stopping = true; notifyAll(); }
        }
        private void run() {
            try {
                while (true) {
                    Runnable next;
                    synchronized (this) {
                        while (terminalSignal == null && normal.isEmpty() && control.isEmpty() && shutdownSignal == null && oldestSignal() == null && !stopping) {
                            try { wait(); } catch (InterruptedException ex) { Thread.currentThread().interrupt(); stopping = true; }
                        }
                        if (stopping && normal.isEmpty() && control.isEmpty() && shutdownSignal == null) return;
                        ActorItem item = oldestSignal();
                        if (shutdownSignal != null && (item == null || shutdownSequence < item.sequence())) {
                            next = shutdownSignal;
                            shutdownSignal = null;
                        } else if (item != null) {
                            next = item.task();
                            if (item == terminalSignal) terminalSignal = null;
                            else if (item == control.peekFirst()) control.removeFirst();
                            else for (int i = 0; i < deadlines.length; i++)
                                if (deadlines[i] == item) deadlines[i] = null;
                        } else next = normal.removeFirst();
                        notifyAll();
                    }
                    try { next.run(); } catch (Throwable ignored) { }
                }
            } finally { /* Termination is observed by join(), outside this actor. */ }
        }
    }

    private final class AdapterWorker {
        private final Deque<Runnable> ordinary = new ArrayDeque<>();
        private final Deque<Runnable> control = new ArrayDeque<>();
        private final Thread thread;
        private boolean closing;
        private boolean closeQueued;
        private Runnable onExit;
        AdapterWorker() {
            thread = new Thread(this::run, "indoroleplay-runtime-adapter");
            thread.setDaemon(true); thread.start();
        }
        synchronized boolean offer(Runnable task) {
            if (closing || ordinary.size() >= ADAPTER_ORDINARY_CAPACITY) return false;
            ordinary.addLast(task); notifyAll(); return true;
        }
        synchronized boolean offerControl(Runnable task) {
            if (closing || control.size() >= ADAPTER_CONTROL_CAPACITY) return false;
            control.addLast(task); notifyAll(); return true;
        }
        synchronized void closeAfterDrain(Runnable done) {
            if (closeQueued) return;
            closeQueued = true; closing = true; onExit = done; notifyAll();
        }
        private void run() {
            try {
                while (true) {
                    Runnable task;
                    synchronized (this) {
                        while (ordinary.isEmpty() && control.isEmpty() && !closing) {
                            try { wait(); } catch (InterruptedException ex) { Thread.currentThread().interrupt(); closing = true; }
                        }
                        if (ordinary.isEmpty() && control.isEmpty() && closing) return;
                        task = !control.isEmpty() ? control.removeFirst() : ordinary.removeFirst();
                        notifyAll();
                    }
                    try { task.run(); } catch (Throwable ignored) { }
                }
            } finally { if (onExit != null) onExit.run(); }
        }
    }

    private final class DeliveryWorker {
        private Runnable pending;
        private boolean closing;
        private boolean running;
        private Runnable onExit;
        private final Thread thread;
        DeliveryWorker() {
            thread = new Thread(this::run, "indoroleplay-runtime-events");
            thread.setDaemon(true); thread.start();
        }
        synchronized boolean offer(Runnable task) {
            if (closing || pending != null || DELIVERY_WORKER_PENDING_CAPACITY != 1) return false;
            pending = task; notifyAll(); return true;
        }
        synchronized void closeAfterDrain(Runnable done) {
            if (closing) return;
            closing = true; onExit = done; notifyAll();
        }
        private void run() {
            try {
                while (true) {
                    Runnable task;
                    synchronized (this) {
                        while (pending == null && !closing) {
                            try { wait(); } catch (InterruptedException ex) { Thread.currentThread().interrupt(); closing = true; }
                        }
                        if (pending == null && closing) return;
                        task = pending; pending = null; running = true;
                    }
                    try { task.run(); } catch (Throwable ignored) { }
                    synchronized (this) { running = false; notifyAll(); }
                }
            } finally { if (onExit != null) onExit.run(); }
        }
    }
}
