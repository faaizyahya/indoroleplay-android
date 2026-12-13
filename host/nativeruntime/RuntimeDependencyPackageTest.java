package host.nativeruntime;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Synthetic ELF fixtures test the package checker; no game or runtime binary is used. */
public final class RuntimeDependencyPackageTest {
    private static final long WAIT_SECONDS = 3;
    private static final int AARCH64 = 183;
    private static final List<String> SYSTEM = List.of("libandroid.so", "libc.so", "libdl.so", "libEGL.so",
            "libGLESv1_CM.so", "libGLESv2.so", "liblog.so", "libm.so", "libOpenSLES.so",
            "libstdc++.so", "libz.so");
    private static final List<String> JNI_EXPORTS = List.of("JNI_OnLoad",
            "Java_com_nvidia_devtech_NvEventQueueActivity_jniNvAPKInit");

    private int passed;
    private final List<Path> fixtureRoots = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        RuntimeDependencyPackageTest tests = new RuntimeDependencyPackageTest();
        try {
            tests.validArm64PackageAndDynamicClosure();
            tests.missingLibraryIsNamed();
            tests.incompatibleElfArchitectureIsRejected();
            tests.missingTransitiveDependencyIsRejected();
            tests.missingJniExportIsRejected();
            tests.unexpectedLibraryIsRejected();
            tests.loadOrderAndRepeatedRequestAreStable();
            tests.partialLoadFailureNeverReportsReady();
            tests.mainJniLoadFailureRemainsDisabled();
            tests.cancellationDuringLoadPreventsLaterLibraries();
            tests.cancellationAfterFinalMappingRemainsPartial();
            tests.authorizationGatesRunBeforeLoad();
            System.out.println("NATIVE_RUNTIME_DEPENDENCY_TESTS_PASS " + tests.passed);
        } finally {
            tests.removeFixtures();
        }
    }

    private void validArm64PackageAndDynamicClosure() throws Exception {
        Path dir = packageDir();
        RuntimeDependencyPackage.Validation result = RuntimeDependencyPackage.inspect(dir);
        check(result.valid(), "valid synthetic AArch64 package rejected: " + result.errors());
        check(result.libraries().size() == 3, "all required runtime libraries must be inspected");
        check(result.libraries().get("libGTASA.so").exportedSymbols().containsAll(JNI_EXPORTS),
                "JNI dynamic exports must be validated");
        check(result.libraries().get("libGTASA.so").sha256().length() == 64,
                "manifest must include the actual file digest");
        passed++;
    }

    private void missingLibraryIsNamed() throws Exception {
        Path dir = packageDir();
        Files.delete(dir.resolve("libOpenAL64.so"));
        var result = RuntimeDependencyPackage.inspect(dir);
        check(!result.valid() && result.diagnostic().contains("missing required runtime library: libOpenAL64.so"),
                "missing runtime filename must be explicit");
        passed++;
    }

    private void incompatibleElfArchitectureIsRejected() throws Exception {
        Path dir = packageDir();
        writeElf(dir.resolve("libOpenAL64.so"), "libOpenAL64.so", 40,
                SYSTEM, List.of("alGetString"));
        var result = RuntimeDependencyPackage.inspect(dir);
        check(!result.valid() && result.diagnostic().contains("ELF machine is not AArch64"),
                "wrong ABI must fail before load");
        passed++;
    }

    private void missingTransitiveDependencyIsRejected() throws Exception {
        Path dir = packageDir();
        List<String> needed = new ArrayList<>(SYSTEM);
        needed.add("libSCAnd.so");
        needed.add("libOpenAL64.so");
        needed.add("libNotBundled.so");
        writeElf(dir.resolve("libGTASA.so"), "libGTASA.so", AARCH64, needed, JNI_EXPORTS);
        var result = RuntimeDependencyPackage.inspect(dir);
        check(!result.valid() && result.diagnostic().contains("unresolved non-system dependency libNotBundled.so"),
                "missing transitive dependency must be reported by its SONAME");
        passed++;
    }

    private void missingJniExportIsRejected() throws Exception {
        Path dir = packageDir();
        List<String> exports = List.of("JNI_OnLoad");
        List<String> needed = new ArrayList<>(SYSTEM);
        needed.add("libSCAnd.so");
        needed.add("libOpenAL64.so");
        writeElf(dir.resolve("libGTASA.so"), "libGTASA.so", AARCH64, needed, exports);
        var result = RuntimeDependencyPackage.inspect(dir);
        check(!result.valid() && result.diagnostic().contains(
                        "missing required JNI export Java_com_nvidia_devtech_NvEventQueueActivity_jniNvAPKInit"),
                "missing direct JNI method export must be diagnosed");
        passed++;
    }

    private void unexpectedLibraryIsRejected() throws Exception {
        Path dir = packageDir();
        writeElf(dir.resolve("libirp_jni_harness.so"), "libirp_jni_harness.so", AARCH64, SYSTEM, List.of());
        var result = RuntimeDependencyPackage.inspect(dir);
        check(!result.valid() && result.diagnostic().contains("unexpected unvalidated runtime library: libirp_jni_harness.so"),
                "instrumentation-only JNI fixtures must never satisfy or enter the production runtime package");
        passed++;
    }

    private void loadOrderAndRepeatedRequestAreStable() throws Exception {
        Path dir = packageDir();
        RuntimeLibraryLoadGate gate = new RuntimeLibraryLoadGate();
        List<String> calls = new ArrayList<>();
        var first = gate.load(dir, true, true, calls::add);
        var second = gate.load(dir, true, true, calls::add);
        check(first.librariesLoaded(), "validated synthetic package must load");
        check(calls.equals(List.of("SCAnd", "OpenAL64", "GTASA")), "dependency load order is incorrect: " + calls);
        check(first == second && calls.size() == 3, "repeated request must reuse the stable result without duplicate loads");
        passed++;
    }

    private void partialLoadFailureNeverReportsReady() throws Exception {
        Path dir = packageDir();
        RuntimeLibraryLoadGate gate = new RuntimeLibraryLoadGate();
        List<String> calls = new ArrayList<>();
        var outcome = gate.load(dir, true, true, name -> {
            calls.add(name);
            if (name.equals("OpenAL64")) throw new UnsatisfiedLinkError("synthetic failure");
        });
        check(outcome.state() == RuntimeLibraryLoadGate.State.FAILED_PARTIAL,
                "failure after a dependency was mapped must be terminal and retained");
        check(calls.equals(List.of("SCAnd", "OpenAL64")), "main library must not load after dependency failure");
        check(!outcome.librariesLoaded(), "partial load must never report runtime ready");
        check(gate.load(dir, true, true, calls::add) == outcome, "failed process-local load cannot be retried");
        passed++;
    }

    private void mainJniLoadFailureRemainsDisabled() throws Exception {
        Path dir = packageDir();
        RuntimeLibraryLoadGate gate = new RuntimeLibraryLoadGate();
        List<String> calls = new ArrayList<>();
        var outcome = gate.load(dir, true, true, name -> {
            calls.add(name);
            if (name.equals("GTASA")) throw new UnsatisfiedLinkError("synthetic JNI_OnLoad rejection");
        });
        check(outcome.state() == RuntimeLibraryLoadGate.State.FAILED_PARTIAL,
                "main JNI load failure after dependency loads must be retained and fail closed");
        check(calls.equals(List.of("SCAnd", "OpenAL64", "GTASA")), "load must stop at JNI failure");
        check(!outcome.librariesLoaded(), "JNI_OnLoad failure cannot mark the runtime loaded");
        passed++;
    }

    private void cancellationDuringLoadPreventsLaterLibraries() throws Exception {
        Path dir = packageDir();
        RuntimeLibraryLoadGate gate = new RuntimeLibraryLoadGate();
        CountDownLatch firstEntered = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        List<String> calls = java.util.Collections.synchronizedList(new ArrayList<>());
        AtomicReference<RuntimeLibraryLoadGate.Outcome> result = new AtomicReference<>();
        Thread worker = new Thread(() -> result.set(gate.load(dir, true, true, name -> {
            calls.add(name);
            if (name.equals("SCAnd")) {
                firstEntered.countDown();
                if (!releaseFirst.await(WAIT_SECONDS, TimeUnit.SECONDS))
                    throw new IllegalStateException("test latch timed out");
            }
        })), "synthetic-runtime-load");
        worker.start();
        await(firstEntered, "first dependency loader was not entered");
        check(gate.cancel(), "load cancellation should be accepted while a load is in progress");
        releaseFirst.countDown();
        worker.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
        check(!worker.isAlive(), "load worker must settle after the injected library call returns");
        check(result.get().state() == RuntimeLibraryLoadGate.State.FAILED_PARTIAL,
                "cancel after a library maps must preserve fail-closed partial state");
        check(calls.equals(List.of("SCAnd")), "cancellation must prevent OpenAL and GTASA loads");
        passed++;
    }

    private void cancellationAfterFinalMappingRemainsPartial() throws Exception {
        Path dir = packageDir();
        RuntimeLibraryLoadGate gate = new RuntimeLibraryLoadGate();
        List<String> calls = new ArrayList<>();
        var outcome = gate.load(dir, true, true, name -> {
            calls.add(name);
            if (name.equals("GTASA"))
                check(gate.cancel(), "cancellation during the final mapping must be accepted");
        });
        check(outcome.state() == RuntimeLibraryLoadGate.State.FAILED_PARTIAL,
                "cancellation after the last mapping cannot report a loaded runtime");
        check(!outcome.librariesLoaded(), "cancelled final mapping must remain fail-closed");
        check(calls.equals(List.of("SCAnd", "OpenAL64", "GTASA")),
                "cancellation at the final mapping must not repeat or skip loads");
        passed++;
    }

    private void authorizationGatesRunBeforeLoad() throws Exception {
        Path dir = packageDir();
        RuntimeLibraryLoadGate gate = new RuntimeLibraryLoadGate();
        List<String> calls = new ArrayList<>();
        var denied = gate.load(dir, false, true, calls::add);
        check(denied.state() == RuntimeLibraryLoadGate.State.NEW && calls.isEmpty(),
                "rights denial must happen before loading");
        var dataDenied = gate.load(dir, true, false, calls::add);
        check(dataDenied.state() == RuntimeLibraryLoadGate.State.NEW && calls.isEmpty(),
                "unverified data must gate loading");
        passed++;
    }

    private Path packageDir() throws IOException {
        Path root = Files.createTempDirectory("irp-runtime-fixture-");
        fixtureRoots.add(root);
        Path abi = Files.createDirectory(root.resolve("arm64-v8a"));
        writeElf(abi.resolve("libSCAnd.so"), "libSCAnd.so", AARCH64,
                List.of("libc.so", "libm.so", "liblog.so", "libdl.so", "libz.so", "libGLESv1_CM.so"), List.of());
        writeElf(abi.resolve("libOpenAL64.so"), "libOpenAL64.so", AARCH64,
                List.of("libc.so", "libm.so", "liblog.so", "libdl.so", "libz.so", "libOpenSLES.so"),
                List.of("alGetString"));
        List<String> gameNeeded = new ArrayList<>(SYSTEM);
        gameNeeded.add("libSCAnd.so");
        gameNeeded.add("libOpenAL64.so");
        writeElf(abi.resolve("libGTASA.so"), "libGTASA.so", AARCH64, gameNeeded, JNI_EXPORTS);
        return abi;
    }

    private void removeFixtures() throws IOException {
        IOException failure = null;
        for (Path root : fixtureRoots) {
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    try {
                        Files.deleteIfExists(path);
                    } catch (IOException cleanupFailure) {
                        if (failure == null) failure = cleanupFailure;
                        else failure.addSuppressed(cleanupFailure);
                    }
                }
            }
        }
        if (failure != null) throw failure;
    }

    private static void writeElf(Path path, String soname, int machine, List<String> needed,
                                 List<String> exports) throws IOException {
        final int size = 0x2000;
        final int phoff = 64;
        final int dynamicOffset = 0x200;
        final int stringOffset = 0x400;
        final int symbolOffset = 0x800;
        final int hashOffset = 0xc00;
        ByteBuffer data = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
        data.put(0, (byte) 0x7f); data.put(1, (byte) 'E'); data.put(2, (byte) 'L'); data.put(3, (byte) 'F');
        data.put(4, (byte) 2); data.put(5, (byte) 1); data.put(6, (byte) 1);
        data.putShort(16, (short) 3); data.putShort(18, (short) machine); data.putInt(20, 1);
        data.putLong(32, phoff); data.putLong(40, 0);
        data.putShort(52, (short) 64); data.putShort(54, (short) 56); data.putShort(56, (short) 2);

        // One load segment maps the complete synthetic image; PT_DYNAMIC holds the tags below.
        int load = phoff;
        data.putInt(load, 1); data.putInt(load + 4, 6); data.putLong(load + 8, 0); data.putLong(load + 16, 0);
        data.putLong(load + 32, size); data.putLong(load + 40, size); data.putLong(load + 48, 0x1000);
        int dynamic = phoff + 56;
        int dynamicCount = needed.size() + 8;
        long dynamicSize = (long) dynamicCount * 16;
        data.putInt(dynamic, 2); data.putInt(dynamic + 4, 6);
        data.putLong(dynamic + 8, dynamicOffset); data.putLong(dynamic + 16, dynamicOffset);
        data.putLong(dynamic + 32, dynamicSize); data.putLong(dynamic + 40, dynamicSize);

        List<String> strings = new ArrayList<>();
        strings.add(soname); strings.addAll(needed); strings.addAll(exports);
        java.util.Map<String, Integer> offsets = new java.util.LinkedHashMap<>();
        int stringCursor = 1;
        for (String string : strings) {
            if (offsets.containsKey(string)) continue;
            offsets.put(string, stringCursor);
            byte[] bytes = string.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            for (byte value : bytes) data.put(stringOffset + stringCursor++, value);
            stringCursor++;
        }
        int tagIndex = 0;
        for (String item : needed) putDynamic(data, dynamicOffset + 16 * tagIndex++, 1, offsets.get(item));
        putDynamic(data, dynamicOffset + 16 * tagIndex++, 14, offsets.get(soname));
        putDynamic(data, dynamicOffset + 16 * tagIndex++, 5, stringOffset);
        putDynamic(data, dynamicOffset + 16 * tagIndex++, 10, stringCursor);
        putDynamic(data, dynamicOffset + 16 * tagIndex++, 6, symbolOffset);
        putDynamic(data, dynamicOffset + 16 * tagIndex++, 11, 24);
        putDynamic(data, dynamicOffset + 16 * tagIndex++, 4, hashOffset);
        putDynamic(data, dynamicOffset + 16 * tagIndex, 0, 0);

        int symbolCount = exports.size() + 1;
        data.putInt(hashOffset, 1); data.putInt(hashOffset + 4, symbolCount);
        for (int i = 0; i < exports.size(); i++) {
            int symbol = symbolOffset + (i + 1) * 24;
            data.putInt(symbol, offsets.get(exports.get(i)));
            data.put(symbol + 4, (byte) 0x12); // STB_GLOBAL | STT_FUNC
            data.put(symbol + 5, (byte) 0); data.putShort(symbol + 6, (short) 1);
            data.putLong(symbol + 8, 0x1000L + i); data.putLong(symbol + 16, 1);
        }
        Files.write(path, data.array());
    }

    private static void putDynamic(ByteBuffer data, int offset, long tag, long value) {
        data.putLong(offset, tag); data.putLong(offset + 8, value);
    }

    private static void await(CountDownLatch latch, String message) throws InterruptedException {
        check(latch.await(WAIT_SECONDS, TimeUnit.SECONDS), message);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
