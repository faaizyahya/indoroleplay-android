package host.nativeruntime;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Inspects an externally supplied arm64-v8a runtime package without loading or executing it. */
public final class RuntimeDependencyPackage {
    public static final List<String> LOAD_ORDER = List.of("libSCAnd.so", "libOpenAL64.so", "libGTASA.so");

    private static final long MAX_LIBRARY_SIZE = 512L * 1024 * 1024;
    private static final int ELF_HEADER_SIZE = 64;
    private static final int PROGRAM_HEADER_SIZE = 56;
    private static final int PT_LOAD = 1;
    private static final int PT_DYNAMIC = 2;
    private static final long DT_NULL = 0;
    private static final long DT_NEEDED = 1;
    private static final long DT_HASH = 4;
    private static final long DT_STRTAB = 5;
    private static final long DT_SYMTAB = 6;
    private static final long DT_STRSZ = 10;
    private static final long DT_SYMENT = 11;
    private static final long DT_SONAME = 14;
    private static final long DT_GNU_HASH = 0x6ffffef5L;
    private static final int EM_AARCH64 = 183;
    private static final int ET_DYN = 3;
    private static final int STB_GLOBAL = 1;
    private static final int STB_WEAK = 2;
    private static final int STV_DEFAULT = 0;
    private static final int STV_PROTECTED = 3;
    private static final Set<String> REQUIRED_JNI_EXPORTS = Set.of(
            "JNI_OnLoad",
            "Java_com_nvidia_devtech_NvEventQueueActivity_jniNvAPKInit");
    private static final Set<String> ANDROID_SYSTEM_LIBRARIES = Set.of(
            "libandroid.so", "libc.so", "libdl.so", "libEGL.so", "libGLESv1_CM.so",
            "libGLESv2.so", "liblog.so", "libm.so", "libOpenSLES.so", "libstdc++.so", "libz.so");

    private RuntimeDependencyPackage() { }

    public record Library(String fileName, long byteSize, String sha256, String soname,
                          List<String> neededLibraries, Set<String> exportedSymbols) {
        public Library {
            neededLibraries = List.copyOf(neededLibraries);
            exportedSymbols = Collections.unmodifiableSet(new LinkedHashSet<>(exportedSymbols));
        }
    }

    public record Validation(Map<String, Library> libraries, List<String> errors) {
        public Validation {
            libraries = Collections.unmodifiableMap(new LinkedHashMap<>(libraries));
            errors = List.copyOf(errors);
        }
        public boolean valid() { return errors.isEmpty(); }
        public String diagnostic() { return String.join("; ", errors); }
    }

    /**
     * Expected directory shape: {@code <runtime-root>/arm64-v8a/*.so}. All required ELF files
     * must be AArch64 ELF64 shared objects, have matching SONAMEs, and have a closed dependency
     * set containing only these packaged files or the Android system libraries used by this target.
     */
    public static Validation inspect(Path abiDirectory) {
        Map<String, Library> libraries = new LinkedHashMap<>();
        List<String> errors = new ArrayList<>();
        if (abiDirectory == null || !abiDirectory.isAbsolute()) {
            return new Validation(libraries, List.of("runtime ABI directory must be an absolute path"));
        }
        Path root = abiDirectory.normalize();
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            return new Validation(libraries, List.of("runtime ABI directory is missing: " + root));
        }

        for (String required : LOAD_ORDER) {
            Path libraryPath = root.resolve(required);
            if (!Files.isRegularFile(libraryPath, LinkOption.NOFOLLOW_LINKS)) {
                errors.add("missing required runtime library: " + required);
                continue;
            }
            try {
                Library parsed = Elf64.inspect(libraryPath);
                Library library = new Library(parsed.fileName(), parsed.byteSize(), sha256(libraryPath),
                        parsed.soname(), parsed.neededLibraries(), parsed.exportedSymbols());
                libraries.put(required, library);
                if (!required.equals(library.soname())) {
                    errors.add(required + ": SONAME is " + printable(library.soname())
                            + ", expected " + required);
                }
            } catch (IOException | IllegalArgumentException malformed) {
                errors.add(required + ": " + malformed.getMessage());
            }
        }

        try (var files = Files.list(root)) {
            files.filter(path -> path.getFileName().toString().endsWith(".so"))
                    .map(path -> path.getFileName().toString())
                    .filter(name -> !LOAD_ORDER.contains(name))
                    .forEach(name -> errors.add("unexpected unvalidated runtime library: " + name));
        } catch (IOException failure) {
            errors.add("cannot list runtime ABI directory: " + failure.getMessage());
        }

        for (Library library : libraries.values()) {
            for (String needed : library.neededLibraries()) {
                if (!libraries.containsKey(needed) && !ANDROID_SYSTEM_LIBRARIES.contains(needed)) {
                    errors.add(library.fileName() + ": unresolved non-system dependency " + needed);
                }
            }
        }
        Library game = libraries.get("libGTASA.so");
        if (game != null) {
            for (String requiredDependency : List.of("libSCAnd.so", "libOpenAL64.so")) {
                if (!game.neededLibraries().contains(requiredDependency)) {
                    errors.add("libGTASA.so: missing expected DT_NEEDED entry " + requiredDependency);
                }
            }
            for (String symbol : REQUIRED_JNI_EXPORTS) {
                if (!game.exportedSymbols().contains(symbol)) {
                    errors.add("libGTASA.so: missing required JNI export " + symbol);
                }
            }
        }
        return new Validation(libraries, errors);
    }

    private static String printable(String value) { return value == null ? "<missing>" : value; }

    private static String sha256(Path path) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (var input = Files.newInputStream(path)) {
                byte[] buffer = new byte[64 * 1024];
                int count;
                while ((count = input.read(buffer)) != -1) digest.update(buffer, 0, count);
            }
            return java.util.HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError("JVM lacks SHA-256", impossible);
        }
    }

    private static final class Elf64 {
        private final Path path;
        private final FileChannel channel;
        private final long fileSize;
        private final List<LoadSegment> loadSegments = new ArrayList<>();
        private final List<DynamicEntry> dynamicEntries = new ArrayList<>();
        private ByteOrder order = ByteOrder.LITTLE_ENDIAN;
        private long stringTableAddress;
        private long stringTableSize;
        private long symbolTableAddress;
        private long symbolEntrySize;
        private long sysvHashAddress = -1;
        private long gnuHashAddress = -1;

        private Elf64(Path path, FileChannel channel, long fileSize) {
            this.path = path;
            this.channel = channel;
            this.fileSize = fileSize;
        }

        static Library inspect(Path path) throws IOException {
            long size = Files.size(path);
            if (size < ELF_HEADER_SIZE || size > MAX_LIBRARY_SIZE)
                throw new IllegalArgumentException("ELF size is outside the accepted bounds");
            try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
                Elf64 elf = new Elf64(path, channel, size);
                return elf.read();
            }
        }

        private Library read() throws IOException {
            ByteBuffer header = readAt(0, ELF_HEADER_SIZE);
            if (header.get(0) != 0x7f || header.get(1) != 'E' || header.get(2) != 'L' || header.get(3) != 'F')
                throw new IllegalArgumentException("not an ELF file");
            if (header.get(4) != 2) throw new IllegalArgumentException("ELF class is not 64-bit");
            if (header.get(5) != 1) throw new IllegalArgumentException("ELF encoding is not little-endian");
            if (header.get(6) != 1) throw new IllegalArgumentException("unsupported ELF identification version");
            int type = Short.toUnsignedInt(header.getShort(16));
            int machine = Short.toUnsignedInt(header.getShort(18));
            if (type != ET_DYN) throw new IllegalArgumentException("ELF type is not a shared object");
            if (machine != EM_AARCH64) throw new IllegalArgumentException("ELF machine is not AArch64 (EM_AARCH64)");
            if (header.getInt(20) != 1) throw new IllegalArgumentException("unsupported ELF version");

            long programOffset = positive(header.getLong(32), "program-header offset");
            int programEntrySize = Short.toUnsignedInt(header.getShort(54));
            int programCount = Short.toUnsignedInt(header.getShort(56));
            if (programEntrySize < PROGRAM_HEADER_SIZE || programCount == 0 || programCount > 4096)
                throw new IllegalArgumentException("invalid ELF program-header table");
            checkRange(programOffset, (long) programEntrySize * programCount, "program-header table");

            long dynamicOffset = -1;
            long dynamicSize = 0;
            for (int index = 0; index < programCount; index++) {
                long offset = programOffset + (long) index * programEntrySize;
                ByteBuffer program = readAt(offset, PROGRAM_HEADER_SIZE);
                long segmentType = Integer.toUnsignedLong(program.getInt(0));
                long fileOffset = positive(program.getLong(8), "program segment offset");
                long virtualAddress = positive(program.getLong(16), "program segment address");
                long fileBytes = positive(program.getLong(32), "program segment size");
                checkRange(fileOffset, fileBytes, "program segment");
                if (segmentType == PT_LOAD) loadSegments.add(new LoadSegment(virtualAddress, fileOffset, fileBytes));
                if (segmentType == PT_DYNAMIC) { dynamicOffset = fileOffset; dynamicSize = fileBytes; }
            }
            if (dynamicOffset < 0 || dynamicSize < 16 || dynamicSize % 16 != 0)
                throw new IllegalArgumentException("ELF has no valid PT_DYNAMIC segment");
            parseDynamic(dynamicOffset, dynamicSize);
            if (stringTableAddress == 0 || stringTableSize == 0 || symbolTableAddress == 0
                    || symbolEntrySize != 24) {
                throw new IllegalArgumentException("ELF dynamic string or symbol table is incomplete");
            }
            long stringOffset = virtualToFile(stringTableAddress, stringTableSize, "dynamic string table");
            List<String> needed = new ArrayList<>();
            String soname = null;
            for (DynamicEntry entry : dynamicEntries) {
                if (entry.tag() == DT_NEEDED) needed.add(readString(stringOffset, entry.value()));
                if (entry.tag() == DT_SONAME) soname = readString(stringOffset, entry.value());
            }
            Set<String> exports = readExports(stringOffset);
            if (soname == null || soname.isBlank()) throw new IllegalArgumentException("ELF has no DT_SONAME");
            return new Library(path.getFileName().toString(), fileSize, "", soname, needed, exports);
        }

        private void parseDynamic(long offset, long size) throws IOException {
            int entries = Math.toIntExact(size / 16);
            for (int i = 0; i < entries; i++) {
                ByteBuffer dynamic = readAt(offset + (long) i * 16, 16);
                long tag = dynamic.getLong(0);
                long value = positive(dynamic.getLong(8), "dynamic value");
                if (tag == DT_NULL) break;
                dynamicEntries.add(new DynamicEntry(tag, value));
                switch ((int) tag) {
                    case (int) DT_STRTAB -> stringTableAddress = value;
                    case (int) DT_STRSZ -> stringTableSize = value;
                    case (int) DT_SYMTAB -> symbolTableAddress = value;
                    case (int) DT_SYMENT -> symbolEntrySize = value;
                    case (int) DT_HASH -> sysvHashAddress = value;
                    default -> { if (tag == DT_GNU_HASH) gnuHashAddress = value; }
                }
            }
        }

        private Set<String> readExports(long stringOffset) throws IOException {
            long count = sysvHashAddress >= 0 ? sysvSymbolCount() : gnuSymbolCount();
            if (count <= 0 || count > 2_000_000) throw new IllegalArgumentException("invalid dynamic symbol count");
            long symbolsOffset = virtualToFile(symbolTableAddress, Math.multiplyExact(count, symbolEntrySize),
                    "dynamic symbol table");
            Set<String> exports = new LinkedHashSet<>();
            for (long index = 0; index < count; index++) {
                ByteBuffer symbol = readAt(symbolsOffset + index * symbolEntrySize, 24);
                long nameOffset = Integer.toUnsignedLong(symbol.getInt(0));
                int info = Byte.toUnsignedInt(symbol.get(4));
                int visibility = Byte.toUnsignedInt(symbol.get(5)) & 0x3;
                int sectionIndex = Short.toUnsignedInt(symbol.getShort(6));
                int binding = info >>> 4;
                if (nameOffset == 0 || sectionIndex == 0
                        || (binding != STB_GLOBAL && binding != STB_WEAK)
                        || (visibility != STV_DEFAULT && visibility != STV_PROTECTED)) continue;
                exports.add(readString(stringOffset, nameOffset));
            }
            return exports;
        }

        private long sysvSymbolCount() throws IOException {
            long offset = virtualToFile(sysvHashAddress, 8, "SysV hash table");
            ByteBuffer hash = readAt(offset, 8);
            long bucketCount = Integer.toUnsignedLong(hash.getInt(0));
            long symbolCount = Integer.toUnsignedLong(hash.getInt(4));
            if (bucketCount == 0 || symbolCount == 0 || symbolCount > 2_000_000)
                throw new IllegalArgumentException("invalid SysV hash table");
            virtualToFile(sysvHashAddress, 8 + (bucketCount + symbolCount) * 4, "SysV hash table");
            return symbolCount;
        }

        private long gnuSymbolCount() throws IOException {
            if (gnuHashAddress < 0) throw new IllegalArgumentException("ELF has no supported dynamic symbol hash table");
            long offset = virtualToFile(gnuHashAddress, 16, "GNU hash table");
            ByteBuffer header = readAt(offset, 16);
            long buckets = Integer.toUnsignedLong(header.getInt(0));
            long firstSymbol = Integer.toUnsignedLong(header.getInt(4));
            long bloomWords = Integer.toUnsignedLong(header.getInt(8));
            if (buckets == 0 || firstSymbol == 0 || bloomWords == 0 || buckets > 2_000_000 || bloomWords > 2_000_000)
                throw new IllegalArgumentException("invalid GNU hash table");
            long bucketOffset = offset + 16 + bloomWords * 8;
            checkRange(bucketOffset, buckets * 4, "GNU hash buckets");
            ByteBuffer bucketTable = readAt(bucketOffset, Math.toIntExact(buckets * 4));
            long maximum = firstSymbol - 1;
            for (int i = 0; i < buckets; i++) maximum = Math.max(maximum,
                    Integer.toUnsignedLong(bucketTable.getInt(i * 4)));
            if (maximum < firstSymbol) return firstSymbol;
            long chainOffset = bucketOffset + buckets * 4;
            for (long symbol = maximum; symbol < 2_000_000; symbol++) {
                long chainIndex = symbol - firstSymbol;
                long chainFileOffset = chainOffset + chainIndex * 4;
                checkRange(chainFileOffset, 4, "GNU hash chain");
                int chainHash = readAt(chainFileOffset, 4).getInt(0);
                if ((chainHash & 1) != 0) return symbol + 1;
            }
            throw new IllegalArgumentException("unterminated GNU hash chain");
        }

        private String readString(long stringOffset, long index) throws IOException {
            if (index < 0 || index >= stringTableSize) throw new IllegalArgumentException("string offset is out of range");
            long start = stringOffset + index;
            long limit = Math.min(stringOffset + stringTableSize, start + 4096);
            ByteBuffer bytes = readAt(start, Math.toIntExact(limit - start));
            int length = 0;
            while (length < bytes.limit() && bytes.get(length) != 0) length++;
            if (length == bytes.limit()) throw new IllegalArgumentException("unterminated ELF string");
            bytes.position(0);
            bytes.limit(length);
            return StandardCharsets.UTF_8.decode(bytes).toString();
        }

        private long virtualToFile(long address, long length, String label) {
            if (length < 0) throw new IllegalArgumentException(label + " has a negative length");
            for (LoadSegment segment : loadSegments) {
                long segmentEnd = safeAdd(segment.virtualAddress(), segment.fileSize(), label);
                long requestedEnd = safeAdd(address, length, label);
                if (address >= segment.virtualAddress() && requestedEnd <= segmentEnd) {
                    long fileOffset = safeAdd(segment.fileOffset(), address - segment.virtualAddress(), label);
                    checkRange(fileOffset, length, label);
                    return fileOffset;
                }
            }
            throw new IllegalArgumentException(label + " is outside loadable ELF segments");
        }

        private ByteBuffer readAt(long offset, int length) throws IOException {
            checkRange(offset, length, "ELF read");
            ByteBuffer buffer = ByteBuffer.allocate(length).order(order);
            while (buffer.hasRemaining()) {
                int count = channel.read(buffer, offset + buffer.position());
                if (count <= 0) throw new IOException("truncated ELF file");
            }
            buffer.flip();
            buffer.order(order);
            return buffer;
        }

        private void checkRange(long offset, long length, String label) {
            if (offset < 0 || length < 0 || offset > fileSize || length > fileSize - offset)
                throw new IllegalArgumentException(label + " exceeds ELF file bounds");
        }

        private static long positive(long value, String label) {
            if (value < 0) throw new IllegalArgumentException(label + " exceeds supported signed range");
            return value;
        }

        private static long safeAdd(long left, long right, String label) {
            try { return Math.addExact(left, right); }
            catch (ArithmeticException overflow) { throw new IllegalArgumentException(label + " overflows"); }
        }

        private record LoadSegment(long virtualAddress, long fileOffset, long fileSize) { }
        private record DynamicEntry(long tag, long value) { }
    }

    /** CLI used by the opt-in Gradle packaging validator. */
    public static void main(String[] args) {
        if (args.length != 1) {
            System.err.println("usage: RuntimeDependencyPackage <absolute-arm64-v8a-directory>");
            System.exit(2);
        }
        Validation validation = inspect(Path.of(args[0]));
        if (!validation.valid()) {
            for (String error : validation.errors()) System.err.println("RUNTIME_PACKAGE_INVALID: " + error);
            System.exit(3);
        }
        for (String name : LOAD_ORDER) {
            Library library = validation.libraries().get(name);
            System.out.println("RUNTIME_LIBRARY_OK " + library.fileName() + " AArch64 ELF64 "
                    + library.byteSize() + " bytes SHA-256=" + library.sha256() + " SONAME=" + library.soname()
                    + " NEEDED=" + String.join(",", library.neededLibraries()));
        }
        System.out.println("RUNTIME_PACKAGE_VALID arm64-v8a; JNI exports verified");
    }
}
