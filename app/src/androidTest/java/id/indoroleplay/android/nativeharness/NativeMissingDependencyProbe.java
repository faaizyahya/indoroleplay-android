package id.indoroleplay.android.nativeharness;

/** Probe whose DT_NEEDED provider is deliberately omitted from the instrumentation APK. */
public final class NativeMissingDependencyProbe {
    private NativeMissingDependencyProbe() { }
    public static native int nativeCall();
}
