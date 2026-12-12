#!/bin/sh
set -eu

ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/../.." && pwd)
JAVA=/opt/homebrew/Cellar/openjdk@17/17.0.21.1/libexec/openjdk.jdk/Contents/Home/bin/java
JAVAC=/opt/homebrew/Cellar/openjdk@17/17.0.21.1/libexec/openjdk.jdk/Contents/Home/bin/javac

if [ ! -x "$JAVA" ] || [ ! -x "$JAVAC" ]; then
  printf '%s\n' "Required preinstalled JDK 17 executables are unavailable; stopping without installation."
  exit 2
fi

OUT_DIR=$(mktemp -d "${TMPDIR:-/tmp}/indoroleplay-runtimebridge.XXXXXX")
trap 'rm -rf -- "$OUT_DIR"' EXIT HUP INT TERM
cd "$ROOT"
"$JAVAC" --release 17 -d "$OUT_DIR" host/runtimebridge/*.java
"$JAVA" -ea -cp "$OUT_DIR" host.runtimebridge.RuntimeBridgeContractTest
