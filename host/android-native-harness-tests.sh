#!/bin/sh
set -eu

ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
JDK_HOME=${JAVA_HOME:-/opt/homebrew/Cellar/openjdk@17/17.0.21.1/libexec/openjdk.jdk/Contents/Home}
ENGINE_INTEGRATION_DIR=${ANDROID_ENGINE_INTEGRATION_DIR:-}
if [ -z "$ENGINE_INTEGRATION_DIR" ]; then
  printf '%s\n' "Set ANDROID_ENGINE_INTEGRATION_DIR to the pinned engine android-integration directory." >&2
  exit 2
fi
if [ ! -x "$JDK_HOME/bin/java" ] || [ ! -x "$JDK_HOME/bin/javac" ]; then
  printf '%s\n' "A preinstalled JDK 17 is required at JAVA_HOME or $JDK_HOME." >&2
  exit 2
fi
for required in \
  "$ENGINE_INTEGRATION_DIR/java/com/nvidia/devtech/NativeEventThreadTermination.java" \
  "$ENGINE_INTEGRATION_DIR/java/com/nvidia/devtech/RuntimeDataArchivePaths.java" \
  "$ENGINE_INTEGRATION_DIR/java/id/indoroleplay/android/GameDataImportTransaction.java" \
  "$ENGINE_INTEGRATION_DIR/test/com/nvidia/devtech/RuntimeDataArchivePathsTest.java" \
  "$ENGINE_INTEGRATION_DIR/test/id/indoroleplay/android/GameDataImportTransactionTest.java"; do
  if [ ! -f "$required" ]; then
    printf 'Pinned engine host-test source is missing: %s\n' "$required" >&2
    exit 2
  fi
done

OUT_DIR=$(mktemp -d "${TMPDIR:-/tmp}/indoroleplay-native-harness-host.XXXXXX")
trap 'rm -rf -- "$OUT_DIR"' EXIT HUP INT TERM
cd "$ROOT"
"$JDK_HOME/bin/javac" --release 17 -d "$OUT_DIR" \
  host/runtimebridge/*.java \
  host/androidsurface/*.java \
  host/nativeruntime/RuntimeDependencyPackage.java \
  host/nativeruntime/RuntimeLibraryLoadGate.java \
  host/nativeruntime/RuntimeDependencyPackageTest.java \
  host/tests/NativeEventThreadTerminationTest.java \
  "$ENGINE_INTEGRATION_DIR/java/com/nvidia/devtech/NativeEventThreadTermination.java" \
  "$ENGINE_INTEGRATION_DIR/java/com/nvidia/devtech/RuntimeDataArchivePaths.java" \
  "$ENGINE_INTEGRATION_DIR/java/id/indoroleplay/android/GameDataImportTransaction.java" \
  "$ENGINE_INTEGRATION_DIR/test/com/nvidia/devtech/RuntimeDataArchivePathsTest.java" \
  "$ENGINE_INTEGRATION_DIR/test/id/indoroleplay/android/GameDataImportTransactionTest.java"

"$JDK_HOME/bin/java" -ea -cp "$OUT_DIR" host.runtimebridge.RuntimeBridgeContractTest
"$JDK_HOME/bin/java" -ea -cp "$OUT_DIR" host.androidsurface.SurfaceLifetimeRegistryTest
"$JDK_HOME/bin/java" -ea -cp "$OUT_DIR" host.androidsurface.SurfaceTeardownControllerTest
"$JDK_HOME/bin/java" -ea -cp "$OUT_DIR" host.nativeruntime.RuntimeDependencyPackageTest
"$JDK_HOME/bin/java" -ea -cp "$OUT_DIR" com.nvidia.devtech.NativeEventThreadTerminationTest
"$JDK_HOME/bin/java" -ea -cp "$OUT_DIR" com.nvidia.devtech.RuntimeDataArchivePathsTest
"$JDK_HOME/bin/java" -ea -cp "$OUT_DIR" id.indoroleplay.android.GameDataImportTransactionTest
