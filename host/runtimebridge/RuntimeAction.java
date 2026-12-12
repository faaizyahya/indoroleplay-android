package host.runtimebridge;

import java.util.Objects;

/** Discrete semantic request; it never asserts that an action succeeded. */
public sealed interface RuntimeAction permits RuntimeAction.Interact, RuntimeAction.EnterVehicle, RuntimeAction.ExitVehicle {
    String actionId();
    RuntimeSession session();
    long sequence();

    record Interact(String actionId, RuntimeSession session, long sequence) implements RuntimeAction {
        public Interact { validate(actionId, session, sequence); }
    }
    record EnterVehicle(String actionId, RuntimeSession session, long sequence) implements RuntimeAction {
        public EnterVehicle { validate(actionId, session, sequence); }
    }
    record ExitVehicle(String actionId, RuntimeSession session, long sequence) implements RuntimeAction {
        public ExitVehicle { validate(actionId, session, sequence); }
    }

    private static void validate(String id, RuntimeSession session, long sequence) {
        Objects.requireNonNull(id, "actionId");
        Objects.requireNonNull(session, "session");
        if (id.isBlank() || id.length() > 128 || sequence <= 0)
            throw new IllegalArgumentException("invalid action identity or sequence");
    }
}
