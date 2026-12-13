#!/bin/sh
set -eu

ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/../.." && pwd)
JDK=/opt/homebrew/Cellar/openjdk@17/17.0.21.1/libexec/openjdk.jdk/Contents/Home/bin
if [ ! -x "$JDK/java" ] || [ ! -x "$JDK/javac" ]; then
  printf '%s\n' "Required preinstalled JDK 17 executables are unavailable; stopping without installation." >&2
  exit 2
fi
OUT_DIR=$(mktemp -d "${TMPDIR:-/tmp}/indoroleplay-native-runtime.XXXXXX")
trap 'rm -rf -- "$OUT_DIR"' EXIT HUP INT TERM
cd "$ROOT"
"$JDK/javac" --release 17 -d "$OUT_DIR" host/nativeruntime/*.java
"$JDK/java" -ea -cp "$OUT_DIR" host.nativeruntime.RuntimeDependencyPackageTest
