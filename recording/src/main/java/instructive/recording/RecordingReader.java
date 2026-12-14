package instructive.recording;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads a recording written by {@link RecordingWriter}. Section types it doesn't know are
 * skipped. A method record whose code was written in an earlier record of the same
 * compilation (compile id and address) gets that code back, so every record has its
 * method's code if any record did.
 */
public final class RecordingReader {
    private RecordingReader() {}

    public static Recording read(Path file) throws IOException {
        try (InputStream in = new BufferedInputStream(Files.newInputStream(file))) {
            return read(in);
        }
    }

    /** CPU analysis reads shared code but skips memory sample payloads. */
    public static Recording readCpu(Path file) throws IOException {
        try (InputStream in = new BufferedInputStream(Files.newInputStream(file))) {
            return read(in, false);
        }
    }

    /**
     * Reads a whole recording from {@code in}, which is left open.
     *
     * @throws RecordingFormatException if it isn't a recording, has another major
     *     version, is malformed, or is truncated
     */
    public static Recording read(InputStream in) throws IOException {
        return read(in, true);
    }

    private static Recording read(InputStream in, boolean retainMemory) throws IOException {
        byte[] magic = in.readNBytes(RecordingFormat.MAGIC.length);
        if (!Arrays.equals(magic, RecordingFormat.MAGIC)) {
            throw new RecordingFormatException("not a recording: no INSTRUCT magic");
        }
        long major = readVarint(in, "major version");
        long minor = readVarint(in, "minor version");
        if (major != RecordingFormat.MAJOR_VERSION) {
            throw new RecordingFormatException("unsupported major version " + major + ", expected "
                    + RecordingFormat.MAJOR_VERSION);
        }
        // A later minor version may append fields to records, which have no length of
        // their own, so the chunks of a newer file can't be read.
        if (minor > RecordingFormat.MINOR_VERSION) {
            throw new RecordingFormatException("unsupported minor version " + major + "." + minor + ", expected at most "
                    + RecordingFormat.MAJOR_VERSION + "." + RecordingFormat.MINOR_VERSION);
        }

        Environment environment = null;
        String[] dictionary = null;
        List<Window> windows = new ArrayList<>();
        List<MethodRecord> memoryMethods = new ArrayList<>();
        List<byte[]> batches = new ArrayList<>();
        MemoryProfile memory = null;
        boolean seenMemoryInfo = false;
        Map<CompilationKey, byte[]> code = new HashMap<>();
        for (int type; (type = in.read()) >= 0; ) {
            long length = readVarint(in, "section length");
            if (length > Integer.MAX_VALUE - 8) {
                throw new RecordingFormatException("section 0x" + Integer.toHexString(type) + " too long: " + length);
            }
            if (type == RecordingFormat.MEM_BATCH || type == RecordingFormat.MEM_INFO || type == RecordingFormat.MEM_CODE) {
                if (minor < 2 || dictionary == null || seenMemoryInfo) {
                    throw new RecordingFormatException("misplaced memory section");
                }
                seenMemoryInfo = type == RecordingFormat.MEM_INFO;
                if (type == RecordingFormat.MEM_BATCH && (length > MemoryProfile.MAX_BATCH
                        || length % MemoryProfile.RECORD_BYTES != 0)) {
                    throw new RecordingFormatException("invalid memory batch size");
                }
            }
            if (!retainMemory && (type == RecordingFormat.MEM_BATCH || type == RecordingFormat.MEM_INFO)) {
                in.skipNBytes(length);
                continue;
            }
            byte[] payload = in.readNBytes((int) length);
            if (payload.length < length) {
                throw new RecordingFormatException("truncated: section 0x" + Integer.toHexString(type) + " has "
                        + payload.length + " of its " + length + " bytes");
            }
            switch (type) {
                case RecordingFormat.HEADER -> {
                    if (environment != null) {
                        throw new RecordingFormatException("a second HEADER");
                    }
                    environment = readHeader(new Decoder(payload, "HEADER"), minor);
                }
                case RecordingFormat.DICTIONARY -> {
                    if (environment == null || dictionary != null) {
                        throw new RecordingFormatException("DICTIONARY must follow the HEADER, once");
                    }
                    dictionary = readDictionary(new Decoder(payload, "DICTIONARY"));
                }
                case RecordingFormat.CHUNK -> {
                    if (dictionary == null) {
                        throw new RecordingFormatException("CHUNK before the HEADER and DICTIONARY");
                    }
                    Decoder chunk = new Decoder(payload, "CHUNK " + windows.size());
                    windows.add(readChunk(chunk, environment.instructionSizeShift(), dictionary, code));
                }
                case RecordingFormat.MEM_BATCH -> batches.add(payload);
                case RecordingFormat.MEM_CODE -> {
                    Decoder inCode = new Decoder(payload, "MEM_CODE");
                    int size = inCode.readInt("methods");
                    // A later CPU window can refer to this code even when memory analysis is off.
                    for (int i = 0; i < size; i++) {
                        MethodRecord method = readMethod(inCode, environment.instructionSizeShift(), dictionary, code);
                        if (retainMemory) {
                            memoryMethods.add(method);
                        }
                    }
                    inCode.finish();
                }
                case RecordingFormat.MEM_INFO -> {
                    Decoder info = new Decoder(payload, "MEM_INFO");
                    String event = info.readString();
                    String stats = info.readString();
                    List<String> maps = new ArrayList<>(), scopes = new ArrayList<>();
                    int count = info.readInt("maps");
                    for (int i = 0; i < count; i++) maps.add(info.readString());
                    count = info.readInt("scopes");
                    for (int i = 0; i < count; i++) scopes.add(info.readString());
                    info.finish();
                    memory = new MemoryProfile(event, maps, stats, memoryMethods, scopes, batches);
                }
                default -> {
                    // Unknown or experimental: skipped.
                }
            }
        }
        if (environment == null || dictionary == null) {
            throw new RecordingFormatException("truncated: no " + (environment == null ? "HEADER" : "DICTIONARY"));
        }
        if (minor == 2 && !seenMemoryInfo) {
            throw new RecordingFormatException("missing MEM_INFO");
        }
        return new Recording(environment, windows, memory);
    }

    private static long readVarint(InputStream in, String field) throws IOException {
        long value = 0;
        for (int shift = 0; shift < 64; shift += 7) {
            int b = in.read();
            if (b < 0) {
                throw new RecordingFormatException("truncated in the " + field);
            }
            value |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                return value;
            }
        }
        throw new RecordingFormatException(field + ": varint longer than 10 bytes");
    }

    private static Environment readHeader(Decoder in, long minor) throws RecordingFormatException {
        long created = in.readLong("created");
        String osName = in.readString();
        String osVersion = in.readString();
        String osArch = in.readString();
        String libc = in.readString();
        int cpuCount = in.readInt("cpu count");
        String vmName = in.readString();
        String vmVendor = in.readString();
        String vmVersion = in.readString();
        int feature = in.readInt("java feature version");
        String gc = in.readString();
        long maxHeap = in.readLong("max heap");
        int shift = in.readInt("instruction size shift");
        if (shift > 3) {
            throw in.error("instruction size shift out of range: " + shift);
        }
        int flagCount = in.readInt("flag count");
        List<Environment.VmFlag> flags = new ArrayList<>();
        for (int i = 0; i < flagCount; i++) {
            flags.add(new Environment.VmFlag(in.readString(), in.readString()));
        }
        // Added in 1.1.
        String cpu = minor >= 1 ? in.readString() : "";
        String cpuName = minor >= 1 ? in.readString() : "";
        in.finish();
        return new Environment(created, osName, osVersion, osArch, libc, cpuCount, vmName, vmVendor, vmVersion, feature,
                gc, maxHeap, shift, flags, cpu, cpuName);
    }

    private static String[] readDictionary(Decoder in) throws RecordingFormatException {
        int count = in.readInt("string count");
        List<String> strings = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            strings.add(in.readString());
        }
        in.finish();
        return strings.toArray(new String[0]);
    }

    private static Window readChunk(Decoder in, int shift, String[] dictionary, Map<CompilationKey, byte[]> code)
            throws RecordingFormatException {
        long start = in.readLong("window start");
        long end = in.readLong("window end");
        long compiled = in.readLong("compiled samples");
        long interpreted = in.readLong("interpreted samples");
        long stub = in.readLong("stub samples");
        long nativeCode = in.readLong("native samples");
        long unknown = in.readLong("unknown samples");
        int methodCount = in.readInt("method count");
        List<MethodRecord> methods = new ArrayList<>();
        for (int i = 0; i < methodCount; i++) {
            methods.add(readMethod(in, shift, dictionary, code));
        }
        in.finish();
        return new Window(start, end, compiled, interpreted, stub, nativeCode, unknown, methods);
    }

    private static MethodRecord readMethod(Decoder in, int shift, String[] dictionary, Map<CompilationKey, byte[]> code)
            throws RecordingFormatException {
        int profileLength = in.readInt("profile length");
        long codeBegin = in.readVarint();
        long count = in.readLong("count");
        int compileId = in.readSignedInt("compile id");
        int headerOffset = in.readInt("header offset");
        int codeSize = in.readInt("code size");
        int compLevel = in.readSignedInt("comp level");
        String classSignature = string(in, dictionary);
        String methodName = string(in, dictionary);
        String methodSignature = string(in, dictionary);
        int flags = in.readInt("flags");
        int pairs = in.readInt("counter count");
        int[] offsets = new int[pairs];
        int[] counts = new int[pairs];
        long pc = 0;
        for (int i = 0; i < pairs; i++) {
            pc += in.readLong("counter offset") << shift;
            if (pc > Integer.MAX_VALUE) {
                throw in.error("counter offset out of range: " + pc);
            }
            offsets[i] = (int) pc;
            counts[i] = in.readInt("counter");
        }
        CompilationKey key = new CompilationKey(codeBegin, compileId);
        byte[] bytes;
        if ((flags & RecordingFormat.CODE_FOLLOWS) != 0) {
            bytes = in.readBytes(codeSize);
            code.put(key, bytes);
        } else {
            bytes = code.get(key);
            // A record written by another writer might share the key with a different size.
            if (bytes != null && bytes.length != codeSize) {
                bytes = null;
            }
        }
        try {
            return new MethodRecord(profileLength, codeBegin, count, compileId, headerOffset, codeSize, compLevel,
                    classSignature, methodName, methodSignature, (flags & RecordingFormat.MISSING_COUNTS) != 0, offsets,
                    counts, bytes);
        } catch (IllegalArgumentException e) {
            throw in.error(e.getMessage());
        }
    }

    private static String string(Decoder in, String[] dictionary) throws RecordingFormatException {
        int code = in.readInt("dictionary code");
        if (code >= dictionary.length) {
            throw in.error("dictionary code " + code + " out of range: " + dictionary.length + " strings");
        }
        return dictionary[code];
    }

    private record CompilationKey(long codeBegin, int compileId) {}
}
