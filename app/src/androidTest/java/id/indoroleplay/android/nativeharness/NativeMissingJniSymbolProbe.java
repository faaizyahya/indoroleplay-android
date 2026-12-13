package id.indoroleplay.android.nativeharness;

/** The test DSO loads but intentionally exports no method matching this declaration. */
public final class NativeMissingJniSymbolProbe {
    private NativeMissingJniSymbolProbe() { }
    public static native int nativeMethodThatIsNotExported();
}
