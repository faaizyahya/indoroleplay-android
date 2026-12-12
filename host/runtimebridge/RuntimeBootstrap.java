package host.runtimebridge;

import java.util.Objects;

/** Application-facing, runtime-neutral lifecycle and command API. */
public interface RuntimeBootstrap {
    enum State {
        APP_READY, STARTING, RUNTIME_LOADED, INITIALIZED,
        FIRST_FRAME_PRESENTED, GAMEPLAY_READY, STOPPING,
        STOPPED, FAILED, CANCELLED, TIMED_OUT
    }

    enum ResultStatus { ACCEPTED, REJECTED }
    enum CommandStatus { ACCEPTED, REJECTED, UNSUPPORTED }

    record StartResult(ResultStatus status, RuntimeSession session, RuntimeError error) {
        public StartResult {
            Objects.requireNonNull(status, "status");
            if (status == ResultStatus.ACCEPTED && (session == null || error != null))
                throw new IllegalArgumentException("accepted start requires session only");
            if (status == ResultStatus.REJECTED && (session != null || error == null))
                throw new IllegalArgumentException("rejected start requires error only");
        }
        public static StartResult accepted(RuntimeSession session) {
            return new StartResult(ResultStatus.ACCEPTED, session, null);
        }
        public static StartResult rejected(RuntimeError error) {
            return new StartResult(ResultStatus.REJECTED, null, Objects.requireNonNull(error));
        }
    }

    record InputResult(CommandStatus status, RuntimeError error) {
        public InputResult {
            Objects.requireNonNull(status, "status");
            if ((status == CommandStatus.ACCEPTED) != (error == null))
                throw new IllegalArgumentException("input result status/error mismatch");
        }
        public static InputResult accepted() { return new InputResult(CommandStatus.ACCEPTED, null); }
        public static InputResult rejected(RuntimeError error) {
            return new InputResult(CommandStatus.REJECTED, Objects.requireNonNull(error));
        }
    }

    record ActionResult(CommandStatus status, String actionId, long actionSequence, RuntimeError error) {
        public ActionResult {
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(actionId, "actionId");
            if (actionSequence <= 0) throw new IllegalArgumentException("actionSequence must be positive");
            if ((status == CommandStatus.ACCEPTED) != (error == null))
                throw new IllegalArgumentException("action result status/error mismatch");
        }
        public static ActionResult accepted(RuntimeAction action) {
            return new ActionResult(CommandStatus.ACCEPTED, action.actionId(), action.sequence(), null);
        }
        public static ActionResult rejected(RuntimeAction action, CommandStatus status, RuntimeError error) {
            if (status == CommandStatus.ACCEPTED) throw new IllegalArgumentException("expected rejection");
            return new ActionResult(status, action.actionId(), action.sequence(), Objects.requireNonNull(error));
        }
    }

    @FunctionalInterface
    interface RuntimeEventSink { void onEvent(RuntimeEvent event); }

    StartResult start(RuntimeRequest request, SurfaceHandle surface, RuntimeEventSink sink);
    void cancel(RuntimeSession session);
    void stop(RuntimeSession session);
    InputResult submitInput(RuntimeSession session, InputFrame frame);
    ActionResult requestAction(RuntimeSession session, RuntimeAction action);
    State state();
    RuntimeSession currentSession();
    RuntimeError lastError();
}
