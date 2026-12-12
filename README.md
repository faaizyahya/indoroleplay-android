# IndoRoleplay Android shell

This repository contains the Android application shell and host-side Runtime Bridge/Surface ownership code. The current app provides a single-folder SAF intake flow for user-supplied GTA SA 2.10 data. Imported files are copied into app-private storage and are not uploaded or packaged into the APK. The app currently has no authorized native gameplay runtime: native loading and **PLAY** remain disabled.

## Local engine-source dependency

`app/build.gradle.kts` reads the Android integration Java sources and SAF instrumentation test from the sibling checkout `../indoroleplay-gta-android-engine`. Clone or place that separately maintained engine integration repository next to this project before building. This project does not include the GTA engine source or game data.

## Build and checks

The validated local baseline is JDK 17, Gradle 9.7.0, Android SDK Platform 37, with Gradle/plugin artifacts already cached. Set `ANDROID_HOME` or `ANDROID_SDK_ROOT` for the installed SDK. With the sibling engine checkout available, build the shell and compile its Android instrumentation sources with:

```sh
./gradlew --offline :app:assembleDebug :app:compileDebugAndroidTestJavaWithJavac
```

Run the platform-neutral Runtime Bridge contract tests with `host/runtimebridge/test.sh`. The host Surface tests do not emulate Android lifecycle behavior. The SAF instrumentation test requires an Android device or emulator and has only been compile-validated so far.

## Local-only files

Build output, APKs, signing materials, native libraries, OBB archives, and runtime-data directories are excluded by `.gitignore`. Do not commit user game data, proprietary binaries, signing credentials, or generated APKs.
