# Android JNI Test Harness

This harness is a set of original IndoRoleplay test fixtures. It validates NDK output, Android test-APK packaging, class-loader behavior, JNI registration, calls, callbacks, and failure handling. It contains no GTA gameplay, game data, or third-party native runtime code.

## Isolation

- CMake sources live under `app/src/androidTest/cpp/`.
- Gradle builds them for the application's existing `arm64-v8a` ABI policy and stages a fixed allowlist into `app-debug-androidTest.apk` only.
- The ordinary `app-debug.apk` must contain zero native libraries.
- The intentionally missing dependency provider is built for linking but omitted from the instrumentation APK.
- Test libraries use `irp_*` names. Production validation continues to require only the three separately supplied production runtime filenames; test fixtures are rejected as unexpected libraries.
- `NativeRuntimeJni.disabled()` remains the production default and PLAY remains disabled.

## Fixture libraries

| Test library | Purpose |
|---|---|
| `libirp_jni_dependency.so` | Provides a synthetic value used by the primary JNI fixture. |
| `libirp_jni_harness.so` | Registers test JNI methods in `JNI_OnLoad`, checks dependency availability, models a tiny init/stop state, and calls a Java callback. |
| `libirp_missing_dependency_probe.so` | Has `DT_NEEDED` on `libirp_missing_provider.so`, which is deliberately not packaged. Loading must fail. |
| `libirp_missing_jni_symbol.so` | Loads but has no implementation for the test Java native method. Invocation must fail. |
| `libirp_jni_load_failure.so` | Returns `JNI_ERR` from `JNI_OnLoad`. Loading must fail. |

The test-only JNI API is documented in `NativeHarnessJni.java` and `native_harness.cpp`. The positive path checks that the dependency is callable during the main library's `JNI_OnLoad`, which confirms dependency load ordering. Initialization supports success, repeat-init rejection, partial failure, idempotent shutdown, and state reset. Callback delivery is synchronous on the invoking Java thread.

## Local validation

```sh
export JAVA_HOME=/path/to/preinstalled/jdk-17
export ANDROID_HOME=/path/to/android-sdk
export ANDROID_ENGINE_INTEGRATION_DIR=/path/to/gtasa-android-matching/android-integration

host/android-native-harness-tests.sh
gradle --offline --no-daemon \
  -PindoroleplayEngineIntegrationDir="$ANDROID_ENGINE_INTEGRATION_DIR" \
  :app:assembleDebug :app:assembleDebugAndroidTest :app:compileDebugAndroidTestJavaWithJavac

NATIVE_HARNESS_OUTPUT_DIR="$PWD/app/build/nativeHarness/output/arm64-v8a" \
  host/verify-native-harness-packaging.sh \
  app/build/outputs/apk/debug/app-debug.apk \
  app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
```

The host runner covers Runtime Bridge, Surface lifetime/teardown, native dependency validation, native event-thread termination, OBB path resolution, and transactional game-data import with synthetic fixtures. The packaging verifier checks AArch64 ELF headers, SONAME, dynamic dependency entries, JNI load symbol, expected test-APK paths, omission of the missing provider, and absence of all native libraries from the ordinary app APK.

## Device-only checks

Instrumentation tests cover real Android `System.loadLibrary`, dependency resolution, JNI registration and invocation, callback delivery, init/stop cases, load failures, production-runtime isolation, Activity recreation, and Surface create/destroy callbacks. They compile and package without a device but cannot execute on the host. A connected ARM64 Android device is required for a device-level result. None of these tests claims GTA initialization, rendering, or gameplay.
