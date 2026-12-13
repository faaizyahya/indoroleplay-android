# IndoRoleplay Android shell

This repository contains the Android application shell and host-side Runtime Bridge/Surface ownership code. The current app provides a single-folder SAF intake flow for user-supplied GTA SA 2.10 data. Imported files are copied into app-private storage and are not uploaded or packaged into the APK. The app currently has no authorized native gameplay runtime: native loading and **PLAY** remain disabled.

## Local engine-source dependency

`app/build.gradle.kts` reads the Android integration Java sources and SAF instrumentation test from an explicit absolute Gradle property. Check out the separately maintained engine repository at the pinned source revision `91cf6f453db835f2f92fc6e6b644a6ad4ffe6d3b`, then pass its `android-integration` directory. The checkout may be anywhere on the local machine; it is not copied into this repository. This project does not include the GTA engine source or game data.

## Build and checks

The validated local baseline is JDK 17, Gradle 9.7.0, Android SDK Platform 37, with Gradle/plugin artifacts already cached. Set `ANDROID_HOME` or `ANDROID_SDK_ROOT` for the installed SDK. Build the shell and compile its Android instrumentation sources with:

```sh
./gradlew --offline \
  -PindoroleplayEngineIntegrationDir=/absolute/path/to/indoroleplay-gta-android-engine/android-integration \
  :app:assembleDebug :app:compileDebugAndroidTestJavaWithJavac
```

Run the platform-neutral Runtime Bridge contract tests with `host/runtimebridge/test.sh`. The host Surface tests do not emulate Android lifecycle behavior. The SAF instrumentation test requires an Android device or emulator and has only been compile-validated so far.

## Optional local native runtime package

Native libraries are never required by the ordinary debug build and are not stored in Git. If an owner has a lawful, compatible ARM64 package and has separately authorized its use, place exactly these files under an external directory:

```text
/absolute/path/to/authorized/runtime/arm64-v8a/libGTASA.so
/absolute/path/to/authorized/runtime/arm64-v8a/libSCAnd.so
/absolute/path/to/authorized/runtime/arm64-v8a/libOpenAL64.so
```

Then opt into packaging with:

```sh
./gradlew --offline \
  -PindoroleplayEngineIntegrationDir=/absolute/path/to/gtasa-android-matching/android-integration \
  -PindoroleplayRuntimeDir=/absolute/path/to/authorized/runtime \
  :app:assembleDebug
```

The packaging task validates the complete `arm64-v8a` directory before native-library merge: ELF64/AArch64 headers, SONAME, `DT_NEEDED` closure, and the two JNI exports required by the legacy activity. Missing, additional, incompatible, or unresolved libraries fail with a named diagnostic. Without `indoroleplayRuntimeDir`, no native libraries are staged and the application remains in its existing disabled state. A successful package check is not proof of distribution rights, native initialization, Surface behavior, or gameplay readiness. See [the runtime dependency manifest](docs/NATIVE_RUNTIME_DEPENDENCY_MANIFEST.md).

## Android JNI instrumentation harness

Original JNI test fixtures are built for `arm64-v8a` with the installed NDK/CMake and packaged only into `app-debug-androidTest.apk`. They use `irp_*` library names and cannot satisfy production runtime validation. Run the host regression set with `ANDROID_ENGINE_INTEGRATION_DIR` pointing at the pinned checkout's `android-integration` directory, then build `:app:assembleDebugAndroidTest`. See [the JNI harness guide](docs/ANDROID_NATIVE_TEST_HARNESS.md). Instrumentation execution requires a connected Android device; a successful package or test-source compile does not establish device loading or GTA gameplay.

## Local-only files

Build output, APKs, signing materials, native libraries, OBB archives, and runtime-data directories are excluded by `.gitignore`. Do not commit user game data, proprietary binaries, signing credentials, or generated APKs.
