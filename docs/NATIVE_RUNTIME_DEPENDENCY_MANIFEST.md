# Native Android Runtime Dependency Manifest

**Target:** Android `arm64-v8a`, app `id.indoroleplay.android`, minSdk 26.

**Current runtime state:** unavailable; native loading and PLAY remain disabled.

**Evidence level:** source and link-metadata inspection only. No runtime `.so` files were found in the app, engine checkout, or native baseline directories supplied for this phase.

## Required packaged libraries

| Filename | ABI / expected ELF | Verified origin and version | Runtime dependencies | JNI role | Android destination | Status |
|---|---|---|---|---|---|---|
| `libGTASA.so` | `arm64-v8a`, ELF64 little-endian, `EM_AARCH64` (183), `ET_DYN`; matching target identifies 49,784,160 bytes and SHA-256 `12527bfdb63889c02d24366629e808cb446d354a2b380348bd661da4edc6af11` | Reconstructed from GTA Reversed matching source at engine revision `91cf6f453db835f2f92fc6e6b644a6ad4ffe6d3b` and original-derived metadata. The output is intended to be byte-identical to the proprietary GTA SA 2.10 Android library; this origin does not grant use or redistribution rights. No built file is present locally. | Source inventory identifies `libSCAnd.so`, `libOpenAL64.so`, and Android system libraries `libandroid.so`, `libc.so`, `libm.so`, `liblog.so`, `libEGL.so`, `libGLESv2.so`, `libOpenSLES.so`, `libstdc++.so`, `libdl.so`. Actual binary `DT_NEEDED` remains unverified without the artifact. | Source defines `JNI_OnLoad`, registers instance methods for `com/nvidia/devtech/NvEventQueueActivity`, and exports `Java_com_nvidia_devtech_NvEventQueueActivity_jniNvAPKInit`. Actual exported-symbol table remains unverified without the artifact. | Supplied externally at `<runtime-root>/arm64-v8a/libGTASA.so`; packaged as `lib/arm64-v8a/libGTASA.so`. | **MISSING; rights unresolved.** |
| `libSCAnd.so` | `arm64-v8a`, ELF64 little-endian, `EM_AARCH64` (183), `ET_DYN` | Engine `orig/arm64/libSCAnd.so.txt` is symbol/link metadata only. It does not contain executable library code. Expected actual source is an owner-supplied, lawfully obtained compatible GTA SA Android runtime package; exact revision/version is not established locally. | Stub metadata lists `libc.so`, `libm.so`, `liblog.so`, `libdl.so`, `libz.so`, and `libGLESv1_CM.so`. Actual binary dependency table remains unverified. | No Java JNI entry point is declared for this dependency in the inspected engine Java contract. It supplies native dependency symbols to the game library. | `<runtime-root>/arm64-v8a/libSCAnd.so` → `lib/arm64-v8a/libSCAnd.so`. | **MISSING; rights unresolved.** |
| `libOpenAL64.so` | `arm64-v8a`, ELF64 little-endian, `EM_AARCH64` (183), `ET_DYN` | Engine `orig/arm64/libOpenAL64.so.txt` is symbol/link metadata only. It does not contain executable library code. Expected actual source is an owner-supplied, lawfully obtained compatible GTA SA Android runtime package; exact revision/version is not established locally. | Stub metadata lists `libc.so`, `libm.so`, `liblog.so`, `libdl.so`, `libz.so`, `libOpenSLES.so`, and `libstdc++.so`. Actual binary dependency table remains unverified. | No Java JNI entry point is declared for this dependency in the inspected engine Java contract. | `<runtime-root>/arm64-v8a/libOpenAL64.so` → `lib/arm64-v8a/libOpenAL64.so`. | **MISSING; rights unresolved.** |

The Android system libraries in the dependency closure come from the device OS and are not copied into the APK. The source tree documents the arm64 target linked for Android API 24; the app's current minSdk is 26. Device-level compatibility still requires runtime testing.

## JNI contract verified from source

Engine source `android-integration/java/com/nvidia/devtech/NvEventQueueActivity.java` declares instance native methods. `src/OSWrapper/OS_AND/BUILD/jnilibs/nv_event/nv_event.cpp` registers these name/signature pairs in `JNI_OnLoad`:

| Java method | JNI descriptor | Native mapping |
|---|---|---|
| `init(boolean)` | `(Z)Z` | `NVEventJNIInit` |
| `touchEvent(int,int,int,MotionEvent)` | `(IIILandroid/view/MotionEvent;)Z` | `NVEventTouchEvent` |
| `multiTouchEvent(int,int,int,int,int,int,MotionEvent)` | `(IIIIIILandroid/view/MotionEvent;)Z` | `NVEventMultiTouchEvent` |
| `multiTouchEvent4(int,int,int,int,int,int,int,int,int,int,MotionEvent)` | `(IIIIIIIIIILandroid/view/MotionEvent;)Z` | `NVEventMultiTouchEvent4` |
| `keyEvent(int,int,int,int,KeyEvent)` | `(IIIILandroid/view/KeyEvent;)Z` | `NVEventKeyEvent` |
| `accelerometerEvent(float,float,float)` | `(FFF)Z` | `NVEventAccelerometerEvent` |
| `cleanup()` | `()V` | `NVEventCleanup` |
| `setWindowSize(int,int)` | `(II)V` | `NVEventSetWindowSize` |
| `quitAndWait()` | `()V` | `NVEventQuitAndWait` |
| `resumeEvent()` / `pauseEvent()` | `()V` | `NVEventResumeEvent` / `NVEventPauseEvent` |
| `imeClosed()` / `lowMemoryEvent()` | `()V` | `NVImeClosed` / `NVLowMemory` |

`jniNvAPKInit(AssetManager)` is an instance native method implemented by exported symbol `Java_com_nvidia_devtech_NvEventQueueActivity_jniNvAPKInit(JNIEnv*, jobject, jobject)` and calls `NvAPKInit`. The JNI table and exported symbol were verified in source, not in a packaged binary. Dynamic registration and actual ABI compatibility still require loading the real library on Android.

The existing compatibility activity owns the Java `Surface` and EGL10 window surface. The native event thread calls back into Java methods such as `InitEGLAndGLES2()` and `swapBuffers()`. The inspected arm64 source does not show an `ANativeWindow_fromSurface` adapter; this package path does not invent one.

## Local staging and verification

The Android build accepts the explicit Gradle property `-PindoroleplayRuntimeDir=/absolute/path/to/runtime-root`. It uses `<root>/arm64-v8a` as the only native source set. Before AGP merges native libraries, `RuntimeDependencyPackage` verifies:

- all three required filenames exist as regular, non-symlink files;
- each is ELF64 little-endian AArch64 shared-object format;
- SONAMEs match filenames;
- every non-platform `DT_NEEDED` dependency resolves within the staged package;
- the main library declares both native dependencies and exposes `JNI_OnLoad` and `Java_com_nvidia_devtech_NvEventQueueActivity_jniNvAPKInit`;
- no unvalidated extra `.so` is silently added to the APK.

The host checker uses no third-party dependencies and its fixtures are synthetic ELF headers/tables. At runtime, libraries load once in this order: `SCAnd`, `OpenAL64`, `GTASA`. Any failure leaves loading disabled; Android cannot unload libraries already mapped into the process, so a partial load requires process restart. Loading libraries does not initialize the game or establish `GAMEPLAY_READY`.

Run synthetic validator tests with:

```sh
host/nativeruntime/test.sh
```

The external source, exact version, SHA-256, full dynamic dependency table, and symbol table will be recorded only after an authorized runtime package is supplied. No placeholder or symbol-only stub is accepted as a runtime library.
