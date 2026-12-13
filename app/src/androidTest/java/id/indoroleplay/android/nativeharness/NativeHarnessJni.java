package id.indoroleplay.android.nativeharness;

/** JNI API for original Android instrumentation-only fixtures; it has no production runtime role. */
public final class NativeHarnessJni {
    public static final int STATE_STOPPED = 0;
    public static final int STATE_READY = 1;
    public static final int STATE_PARTIALLY_INITIALIZED = 2;
    public static final int INIT_FAILURE = -7;

    private NativeHarnessJni() { }

    /** Loading this library also exercises Android resolution of its declared JNI dependency. */
    public static void load() { System.loadLibrary("irp_jni_harness"); }

    public static native boolean nativeDependencyLoadOrderOk();
    public static native int nativeDependencyValue();
    public static native int nativeInitialize(boolean failAfterPartialSetup);
    public static native int nativeState();
    public static native int nativeInitializeCalls();
    public static native int nativeEffectiveShutdownCalls();
    public static native int nativeResetForTest();
    public static native int nativeShutdown();
    public static native boolean nativeSendCallback(Callback callback, int eventCode);

    public interface Callback {
        void onHarnessEvent(int eventCode, String payload);
    }
}
