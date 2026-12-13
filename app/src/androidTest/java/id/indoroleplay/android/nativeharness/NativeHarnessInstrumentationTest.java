package id.indoroleplay.android.nativeharness;

import android.app.Activity;
import android.app.Application;
import android.content.Intent;
import android.test.ActivityInstrumentationTestCase2;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.TextView;

import id.indoroleplay.android.GameActivity;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Device-only JNI and Activity checks. These tests do not start GTA or assert gameplay rendering. */
public final class NativeHarnessInstrumentationTest extends ActivityInstrumentationTestCase2<GameActivity> {
    private static final long WAIT_SECONDS = 10;

    public NativeHarnessInstrumentationTest() { super(GameActivity.class); }

    @Override protected void setUp() throws Exception {
        super.setUp();
        NativeHarnessJni.load();
        NativeHarnessJni.nativeShutdown();
        assertEquals("test counters reset only while native state is stopped", 0,
                NativeHarnessJni.nativeResetForTest());
    }

    @Override protected void tearDown() throws Exception {
        NativeHarnessJni.nativeShutdown();
        super.tearDown();
    }

    public void testDependencyLoadOrderAndRegisteredJavaToNativeCalls() {
        assertTrue("JNI_OnLoad must observe its DT_NEEDED dependency already available",
                NativeHarnessJni.nativeDependencyLoadOrderOk());
        assertEquals(42, NativeHarnessJni.nativeDependencyValue());
    }

    public void testNativeToJavaCallbackDelivery() {
        AtomicInteger receivedCode = new AtomicInteger(-1);
        AtomicReference<String> receivedPayload = new AtomicReference<>();
        boolean delivered = NativeHarnessJni.nativeSendCallback((code, payload) -> {
            receivedCode.set(code);
            receivedPayload.set(payload);
        }, 73);
        assertTrue("native callback must complete without a pending Java exception", delivered);
        assertEquals(73, receivedCode.get());
        assertEquals("synthetic-native-callback", receivedPayload.get());
    }

    public void testInitializationRepeatedShutdownResetAndPartialFailure() {
        assertEquals(NativeHarnessJni.STATE_STOPPED, NativeHarnessJni.nativeState());
        assertEquals(0, NativeHarnessJni.nativeInitialize(false));
        assertEquals(NativeHarnessJni.STATE_READY, NativeHarnessJni.nativeState());
        assertEquals(1, NativeHarnessJni.nativeInitializeCalls());
        assertEquals(1, NativeHarnessJni.nativeInitialize(false));
        assertEquals(1, NativeHarnessJni.nativeInitializeCalls());
        assertEquals(0, NativeHarnessJni.nativeShutdown());
        assertEquals(0, NativeHarnessJni.nativeState());
        assertEquals(1, NativeHarnessJni.nativeEffectiveShutdownCalls());
        assertEquals(0, NativeHarnessJni.nativeShutdown());
        assertEquals("repeated shutdown must be idempotent", 1,
                NativeHarnessJni.nativeEffectiveShutdownCalls());

        assertEquals(NativeHarnessJni.INIT_FAILURE, NativeHarnessJni.nativeInitialize(true));
        assertEquals(NativeHarnessJni.STATE_PARTIALLY_INITIALIZED, NativeHarnessJni.nativeState());
        assertEquals(0, NativeHarnessJni.nativeShutdown());
        assertEquals(NativeHarnessJni.STATE_STOPPED, NativeHarnessJni.nativeState());
        assertEquals("partial initialization must also be reset", 2,
                NativeHarnessJni.nativeEffectiveShutdownCalls());
    }

    public void testMissingTransitiveDependencyFailsClassLoaderLoad() {
        try {
            System.loadLibrary("irp_missing_dependency_probe");
            fail("fixture with an omitted DT_NEEDED provider unexpectedly loaded");
        } catch (UnsatisfiedLinkError expected) {
            assertTrue("diagnostic should identify the omitted provider",
                    expected.getMessage() == null || expected.getMessage().contains("irp_missing_provider"));
        }
    }

    public void testMissingExpectedJniMethodFailsAtInvocation() {
        System.loadLibrary("irp_missing_jni_symbol");
        try {
            NativeMissingJniSymbolProbe.nativeMethodThatIsNotExported();
            fail("native method without a registered/exported implementation unexpectedly succeeded");
        } catch (UnsatisfiedLinkError expected) {
            assertNotNull(expected);
        }
    }

    public void testJniOnLoadFailureIsReported() {
        try {
            System.loadLibrary("irp_jni_load_failure");
            fail("JNI_OnLoad failure unexpectedly loaded");
        } catch (UnsatisfiedLinkError expected) {
            assertNotNull(expected);
        }
    }

    public void testTestLibrariesCannotEnableProductionRuntimeOrPlay() throws Exception {
        assertTrue(NativeHarnessJni.nativeDependencyLoadOrderOk());
        GameActivity activity = getActivity();
        getInstrumentation().waitForIdleSync();
        Button play = findButton(activity.getWindow().getDecorView(), "PLAY");
        TextView status = findTextContaining(activity.getWindow().getDecorView(), "Native runtime unavailable");
        assertNotNull("PLAY control should be present", play);
        assertFalse("test-only libraries must not enable production PLAY", play.isEnabled());
        assertNotNull("production application must remain in its disabled runtime state", status);
    }

    public void testActivityRecreationAndSurfaceLifecycleRemainSafe() throws Exception {
        GameActivity first = getActivity();
        Application application = (Application) getInstrumentation().getTargetContext().getApplicationContext();
        CountDownLatch oldSurfaceDestroyed = new CountDownLatch(1);
        CountDownLatch oldActivityDestroyed = new CountDownLatch(1);
        CountDownLatch replacementSurfaceCreated = new CountDownLatch(1);
        AtomicBoolean replacementSurfaceValid = new AtomicBoolean();
        AtomicReference<GameActivity> firstActivity = new AtomicReference<>(first);
        AtomicReference<GameActivity> replacementActivity = new AtomicReference<>();
        AtomicReference<SurfaceView> replacementSurface = new AtomicReference<>();

        SurfaceView initialSurface = findSurface(first.getWindow().getDecorView());
        assertNotNull("GameActivity must own a SurfaceView", initialSurface);
        initialSurface.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder holder) { }
            @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) { }
            @Override public void surfaceDestroyed(SurfaceHolder holder) { oldSurfaceDestroyed.countDown(); }
        });

        Application.ActivityLifecycleCallbacks lifecycle = new Application.ActivityLifecycleCallbacks() {
            @Override public void onActivityCreated(Activity activity, android.os.Bundle state) {
                if (activity == firstActivity.get()) return;
                if (activity instanceof GameActivity) replacementActivity.set((GameActivity) activity);
                SurfaceView view = findSurface(activity.getWindow().getDecorView());
                if (view == null) return;
                replacementSurface.set(view);
                view.getHolder().addCallback(new SurfaceHolder.Callback() {
                    @Override public void surfaceCreated(SurfaceHolder holder) {
                        replacementSurfaceValid.set(holder.getSurface().isValid());
                        replacementSurfaceCreated.countDown();
                    }
                    @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) { }
                    @Override public void surfaceDestroyed(SurfaceHolder holder) { }
                });
            }
            @Override public void onActivityDestroyed(Activity activity) {
                if (activity == firstActivity.get()) oldActivityDestroyed.countDown();
            }
            @Override public void onActivityStarted(Activity activity) { }
            @Override public void onActivityResumed(Activity activity) { }
            @Override public void onActivityPaused(Activity activity) { }
            @Override public void onActivityStopped(Activity activity) { }
            @Override public void onActivitySaveInstanceState(Activity activity, android.os.Bundle state) { }
        };
        application.registerActivityLifecycleCallbacks(lifecycle);
        try {
            getInstrumentation().runOnMainSync(first::recreate);
            assertTrue("old Surface destruction callback timed out",
                    oldSurfaceDestroyed.await(WAIT_SECONDS, TimeUnit.SECONDS));
            assertTrue("old Activity destruction callback timed out",
                    oldActivityDestroyed.await(WAIT_SECONDS, TimeUnit.SECONDS));
            assertTrue("replacement Surface creation callback timed out",
                    replacementSurfaceCreated.await(WAIT_SECONDS, TimeUnit.SECONDS));
            assertNotNull("replacement Activity SurfaceView should be captured", replacementSurface.get());
            assertTrue("replacement Surface should be valid after creation", replacementSurfaceValid.get());
            assertTrue("native harness remains independent of production readiness",
                    NativeHarnessJni.nativeDependencyLoadOrderOk());
        } finally {
            application.unregisterActivityLifecycleCallbacks(lifecycle);
            GameActivity replacement = replacementActivity.get();
            if (replacement != null && !replacement.isFinishing())
                getInstrumentation().runOnMainSync(replacement::finish);
        }
    }

    private static SurfaceView findSurface(View view) {
        if (view instanceof SurfaceView) return (SurfaceView) view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                SurfaceView result = findSurface(group.getChildAt(i));
                if (result != null) return result;
            }
        }
        return null;
    }

    private static Button findButton(View view, String label) {
        if (view instanceof Button && label.contentEquals(((Button) view).getText())) return (Button) view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                Button result = findButton(group.getChildAt(i), label);
                if (result != null) return result;
            }
        }
        return null;
    }

    private static TextView findTextContaining(View view, String fragment) {
        if (view instanceof TextView && ((TextView) view).getText().toString().contains(fragment))
            return (TextView) view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                TextView result = findTextContaining(group.getChildAt(i), fragment);
                if (result != null) return result;
            }
        }
        return null;
    }
}
