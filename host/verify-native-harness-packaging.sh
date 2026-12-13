#!/bin/sh
set -eu

if [ "$#" -ne 2 ]; then
  printf '%s\n' "Usage: verify-native-harness-packaging.sh <app-debug.apk> <app-debug-androidTest.apk>" >&2
  exit 2
fi
APP_APK=$1
TEST_APK=$2
SDK_ROOT=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
NDK_VERSION=26.3.11579264
if [ -z "$SDK_ROOT" ]; then
  printf '%s\n' "ANDROID_HOME or ANDROID_SDK_ROOT must identify the installed Android SDK." >&2
  exit 2
fi
case "$(uname -s)" in
  Darwin) NDK_HOST=darwin-x86_64 ;;
  Linux) NDK_HOST=linux-x86_64 ;;
  *) printf '%s\n' "Unsupported host OS for NDK inspection." >&2; exit 2 ;;
esac
READELF="$SDK_ROOT/ndk/$NDK_VERSION/toolchains/llvm/prebuilt/$NDK_HOST/bin/llvm-readelf"

if [ ! -x "$READELF" ]; then
  printf 'NDK llvm-readelf is unavailable: %s\n' "$READELF" >&2
  exit 2
fi
APP_ENTRIES=$(unzip -Z1 "$APP_APK")
if printf '%s\n' "$APP_ENTRIES" | grep -q '^lib/'; then
  printf '%s\n' "The ordinary app APK unexpectedly contains native libraries." >&2
  exit 1
fi

TEST_ENTRIES=$(unzip -Z1 "$TEST_APK")
for name in \
  libirp_jni_dependency.so \
  libirp_jni_harness.so \
  libirp_missing_dependency_probe.so \
  libirp_missing_jni_symbol.so \
  libirp_jni_load_failure.so; do
  if ! printf '%s\n' "$TEST_ENTRIES" | grep -Fxq "lib/arm64-v8a/$name"; then
    printf 'Instrumentation APK is missing lib/arm64-v8a/%s\n' "$name" >&2
    exit 1
  fi
done
if printf '%s\n' "$TEST_ENTRIES" | grep -Eq 'lib/arm64-v8a/lib(irp_missing_provider|GTASA|SCAnd|OpenAL64)\.so'; then
  printf '%s\n' "The instrumentation APK contains an omitted provider or production runtime library." >&2
  exit 1
fi

BUILD_OUTPUT=${NATIVE_HARNESS_OUTPUT_DIR:-}
if [ -z "$BUILD_OUTPUT" ]; then
  printf '%s\n' "Set NATIVE_HARNESS_OUTPUT_DIR to app/build/nativeHarness/output/arm64-v8a." >&2
  exit 2
fi
for name in libirp_jni_dependency.so libirp_jni_harness.so libirp_missing_dependency_probe.so \
            libirp_missing_jni_symbol.so libirp_jni_load_failure.so; do
  file="$BUILD_OUTPUT/$name"
  "$READELF" --file-header "$file" | grep -Eq 'Machine:.*AArch64'
  "$READELF" --dynamic-table "$file" | grep -F "SONAME" | grep -F "$name" >/dev/null
done
"$READELF" --dynamic-table "$BUILD_OUTPUT/libirp_jni_harness.so" \
  | grep -F 'libirp_jni_dependency.so' >/dev/null
"$READELF" --dynamic-table "$BUILD_OUTPUT/libirp_missing_dependency_probe.so" \
  | grep -F 'libirp_missing_provider.so' >/dev/null
"$READELF" --dyn-syms "$BUILD_OUTPUT/libirp_jni_harness.so" | grep -F 'JNI_OnLoad' >/dev/null
if "$READELF" --dyn-syms "$BUILD_OUTPUT/libirp_missing_jni_symbol.so" \
  | grep -F 'nativeMethodThatIsNotExported' >/dev/null; then
  printf '%s\n' "Missing-symbol fixture unexpectedly exports a matching JNI method." >&2
  exit 1
fi

printf '%s\n' "ANDROID_NATIVE_HARNESS_PACKAGING_PASS abi=arm64-v8a appNativeLibs=0 testLibraries=5 providerOmitted=true productionLibraries=0"
