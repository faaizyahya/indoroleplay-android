# IndoRoleplay Native ARM64 Build Manifest

**Status:** preparation only. No native build was executed in Phase 4.3.15.

## Android app source dependency

The app consumes Java integration sources from a separate engine checkout; it does not vendor the engine. The required engine checkout is `faaizyahya/gtasa-android-matching` at commit `91cf6f453db835f2f92fc6e6b644a6ad4ffe6d3b`. Pass its `android-integration` directory explicitly:

```sh
./gradlew --offline \
  -PindoroleplayEngineIntegrationDir=/absolute/path/to/gtasa-android-matching/android-integration \
  :app:assembleDebug :app:compileDebugAndroidTestJavaWithJavac
```

The integration directory must contain `java/id/indoroleplay/android/GameDataManager.java` and `androidTest/id/indoroleplay/android/GameDataManagerSafInstrumentationTest.java`. The path may be anywhere local. No engine source, game data, or native library is copied into this app repository or APK.

## Reconstructed ARM64 library build

### Required source inputs

Use the engine checkout at commit `91cf6f453db835f2f92fc6e6b644a6ad4ffe6d3b`, including:

- `src/` and `thirdparty/` C/C++ sources;
- `config/units-arm64.csv`, `config/nonmatching-arm64.csv`, and `config/thirdparty.csv`;
- `orig/arm64/pieces.tar.zst`, `orig/arm64/*.txt`, and `orig/originals.txt`;
- `tools/configure.py`, `tools/cc.sh`, `tools/graft.py`, `tools/split64.py`, `tools/arm64link.py`, `tools/orig.py`, and related Makefile tools;
- `Makefile`, `nix/android-ndk-r15c.nix`, and `nix/ci-shell.nix`.

The build does not require a GTA APK, OBB, complete original `libGTASA.so`, or user game data. The checked-in ARM64 pieces contain original-derived debug/symbol and linking metadata; code, data, unwind contents, and relocation contents are dropped from those pieces. Provenance is documented in engine `docs/source-layout.md`. This provenance does not itself establish rights to use or redistribute the rebuilt output.

### Pinned build environment

The supported target is **Linux x86_64**. The exact ARM64 command used by the engine CI is:

```sh
nix-shell nix/ci-shell.nix --run 'make -j"$(nproc)" ARCH=arm64'
```

`nix/ci-shell.nix` pins `cachix/devenv-nixpkgs` revision `760b85220489f69855e6df78a6d1dad5873f8bf6` with NAR hash `sha256-4AdYH2HoD21mys5lk9NoDcM2Z7iPeEUjxJeGE3Pw278=`. It obtains the official Android NDK r15c Linux x86_64 archive `android-ndk-r15c-linux-x86_64.zip`; `nix/android-ndk-r15c.nix` pins its component fetch with hash `0g5ssb0s5k78vncsas5h9s86k0x1cs9vj9v7lfa65grkcya8h5zh` and the full archive fetch with hash `0phydh9ddy3c8j7k49iwpjg5n3mfh1qpm0qh6ciah0hikwasfx2j`. CI selects only the required components. The separate devenv shell is pinned by `devenv.lock` (devenv revision `a86a087d250cbae59adb95627bc4aa3069a87e6c`, nixpkgs revision `8edc0c72e3a38faf5434e40d1f19431125fe4b30`). The CI `nix-shell` path uses its own fixed nixpkgs tarball pin and does not consume `devenv.lock`.

The matching compiler is Android clang `5.0.300080` from NDK `r15c` / `15.2.4203891`. `tools/cc.sh` runs the Windows-hosted `clang.exe` from the repository's `thirdparty/ndk-r15c-windows/` under Wine. Its `VENDOR.md` identifies the official Windows NDK r15c archive and component hashes; it records LLVM/Clang, GCC Runtime Library Exception, MinGW-w64, and Android SDK licence notices. NDK r15c GCC 4.9 binutils, the Android API 24 sysroot/platform libraries, Wine, `flock` (`util-linux`), GNU make, unzip, zstd, binutils, LLVM tools, curl, and Python with `pyelftools` and `capstone` are declared in the Nix shell. Do not substitute the installed NDK 26.3 or macOS clang for a matching build.

### Expected artifact and verification

The expected output is `build/arm64/libGTASA.so`, a 64-bit AArch64 Android ELF for ABI `arm64-v8a`. `make ARCH=arm64` ends by checking it against `orig/originals.txt` with `tools/orig.py check`. The recorded original-derived identity is **49,784,160 bytes**, SHA-256 `12527bfdb63889c02d24366629e808cb446d354a2b380348bd661da4edc6af11`.

After a successful make, independently inspect the artifact:

```sh
file build/arm64/libGTASA.so
readelf -h build/arm64/libGTASA.so
sha256sum build/arm64/libGTASA.so
python3 tools/orig.py check --arch arm64 build/arm64/libGTASA.so
```

The configured build is intended to reproduce a byte-identical copy of the original proprietary `libGTASA.so`. Treat the output as proprietary: keep it private, do not commit it, package it in an APK, or upload it as a CI artifact without rights clearance. Existing CI builds the output on an ephemeral runner but uploads only progress-report JSON on pushes to `main`; the workflow does not upload `.so` files. CI runs both matching architectures on `ubuntu-24.04` with a 90-minute job timeout.

The symbol-only `orig/arm64/libSCAnd.so.txt` and `orig/arm64/libOpenAL64.so.txt` are link stubs, not Android runtime libraries. Actual compatible `libSCAnd.so` and `libOpenAL64.so` files, their dependency closure, and redistribution rights are separate unresolved runtime requirements.

## Execution options and current capacity

| Option | Assessment |
|---|---|
| Existing Apple Silicon host | Apple M1, 8 GB RAM, 5.3 GiB free at audit. No Nix, devenv, Wine, Docker, Podman, or Multipass was found. The checked-in Nix shell is Linux x86_64-specific; this host's installed NDK 26.3 is not the matching compiler. Do not install a large VM/toolchain with current free space. |
| Temporary Linux x86_64 VM | Technically matches the Nix environment, but no VM is installed and available disk is 5.3 GiB. A suitably provisioned ephemeral disk would need to be confirmed before creation; no exact minimum is published by the project. Not provisioned. |
| Owner-controlled remote Linux host | Suitable if x86_64 Linux, Nix, enough scratch space/RAM, and private output handling are provided. No host or capacity was supplied, so this remains an owner-provided option. |
| Existing GitHub Actions | Workflow `.github/workflows/ci.yml` already uses `ubuntu-24.04`, installs Nix, and runs the same ARM64 make command. It is the closest reproducibility check and uploads no `.so`, but it requires a reachable GitHub remote/push or manual dispatch. Connectivity failed in this phase, so no workflow was triggered or verified. |

The project does not state a minimum RAM or scratch-disk figure. The local disk reading is a point-in-time value, not a guarantee of build capacity. A future build host should check `free -h` and `df -h` before running Nix; retain the build output only in an owner-controlled private location.

## Runtime readiness boundary

Producing the matching library does not provide the two real runtime dependency libraries, legally usable GTA game data, a proven JNI/runtime initialization path, or Android rendering validation. Native loading and PLAY remain disabled until those requirements are separately satisfied and verified.
