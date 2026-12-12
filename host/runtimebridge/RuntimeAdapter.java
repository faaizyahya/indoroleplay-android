package host.runtimebridge;

public interface RuntimeAdapter {
    @FunctionalInterface
    interface CleanupCompletion { void complete(RuntimeError error); }

    RuntimeCapabilities supportedCapabilities();
    void start(RuntimeSession session, RuntimeRequest request, SurfaceHandle surface,
                RuntimeBootstrap.RuntimeEventSink sink) throws Exception;
    void stop(RuntimeSession session, CleanupCompletion completion) throws Exception;
    void release(RuntimeSession session, CleanupCompletion completion) throws Exception;
    void submitInput(RuntimeSession session, InputFrame frame) throws Exception;
    void requestAction(RuntimeSession session, RuntimeAction action) throws Exception;
}
