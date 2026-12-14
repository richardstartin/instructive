package instructive.recording;

import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Writes a recording in the format specified in {@code recording/FORMAT.md}: the magic and
 * version, a HEADER, a DICTIONARY of every string the methods use, then one CHUNK per
 * window. Each method's machine code is written only in its first record that has it;
 * later records of the same compilation (compile id and address) leave it out, and
 * {@link RecordingReader} restores it.
 *
 * <p>An open writer ({@link #open}, {@link #create}) encodes each window straight into a
 * memory-mapped file as it is given, nothing staged on the heap: the file is remapped
 * larger when full, and each section's length, known only once its payload is written,
 * goes in 5 bytes reserved before it. Only the dictionary and the compilations whose code
 * has been written stay on the heap. The dictionary comes first in the file but grows with
 * every window, so the chunks are written from the start of the file, and {@link #close()}
 * encodes the header and dictionary after them to learn their length, moves the chunks up
 * by that much, encodes them again at the start, and truncates the file to its length.
 * Until then the file isn't a readable recording.
 */
public final class RecordingWriter implements Closeable {
    /** How much of the file is mapped at first; the mapping doubles when full. */
    static final int INITIAL_CAPACITY = 4 << 20;

    // The largest single mapping, and so the largest recording.
    private static final long MAX_CAPACITY = Integer.MAX_VALUE;

    // Chunks are moved this many bytes at a time when closing.
    private static final int MOVE_BLOCK = 64 << 10;

    private final Environment environment;
    private final FileChannel channel;
    private final Chunks chunks;
    private final Encoder encoder;
    private boolean closed;

    private RecordingWriter(Environment environment, FileChannel channel, int capacity) throws IOException {
        this.environment = environment;
        this.channel = channel;
        this.chunks = new Chunks(environment.instructionSizeShift());
        this.encoder = new Encoder(channel.map(FileChannel.MapMode.READ_WRITE, 0, capacity), this::remap);
        // A trial run, overwritten by the chunks, so a header that can't be written (a
        // negative field, U+0000 in a string) is refused now, not when closing.
        try {
            chunks.prefix(environment, encoder);
        } catch (UncheckedIOException e) {
            throw e.getCause();
        } finally {
            encoder.position(0);
        }
    }

    /**
     * Creates or replaces {@code file} and maps it, ready for windows. Close the writer to
     * finish the recording.
     */
    public static RecordingWriter open(Path file, Environment environment) throws IOException {
        return open(file, environment, INITIAL_CAPACITY, true);
    }

    /**
     * Creates {@code file}, which mustn't exist, and maps it, ready for windows. Close the
     * writer to finish the recording.
     *
     * @throws java.nio.file.FileAlreadyExistsException if {@code file} exists; it is left
     *     as it is
     */
    public static RecordingWriter create(Path file, Environment environment) throws IOException {
        return open(file, environment, INITIAL_CAPACITY, false);
    }

    static RecordingWriter open(Path file, Environment environment, int initialCapacity) throws IOException {
        return open(file, environment, initialCapacity, true);
    }

    private static RecordingWriter open(Path file, Environment environment, int initialCapacity, boolean replace)
            throws IOException {
        FileChannel channel = replace
                ? FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                        StandardOpenOption.READ, StandardOpenOption.WRITE)
                : FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.READ,
                        StandardOpenOption.WRITE);
        try {
            return new RecordingWriter(environment, channel, initialCapacity);
        } catch (IOException | RuntimeException e) {
            channel.close();
            throw e;
        }
    }

    // The encoder's growth: a mapping of the same file, at least `needed` bytes and
    // double the last. The encoder uses only the new one, so the old one is unmapped.
    private ByteBuffer remap(ByteBuffer current, long needed) throws IOException {
        if (needed > MAX_CAPACITY) {
            throw new IOException("the recording would pass " + MAX_CAPACITY + " bytes");
        }
        long capacity = Math.min(MAX_CAPACITY, Math.max(needed, 2L * current.capacity()));
        ByteBuffer bigger = channel.map(FileChannel.MapMode.READ_WRITE, 0, capacity);
        Unmapper.unmap(current);
        return bigger;
    }

    /**
     * Appends {@code window} as a chunk, encoded straight into the mapped file.
     *
     * @throws IllegalArgumentException if a counter offset isn't a multiple of the
     *     instruction size, or a string contains U+0000; nothing is written
     * @throws IOException if the file couldn't grow, or the recording would pass 2 GiB;
     *     nothing is written
     */
    public synchronized void write(Window window) throws IOException {
        if (closed) {
            throw new IOException("the recording is closed");
        }
        try {
            chunks.encode(window, encoder);
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    /** Append a batch from the reusable native drain buffer. */
    public synchronized void writeMemory(ByteBuffer batch) throws IOException {
        if (closed) {
            throw new IOException("the recording is closed");
        }
        try {
            chunks.batch(batch, encoder);
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    /** Append the sampled compilations for one drain window, sharing code with CPU chunks. */
    public synchronized void writeMemoryMethods(List<MethodRecord> methods) throws IOException {
        if (closed) {
            throw new IOException("the recording is closed");
        }
        try {
            chunks.appendMemory(methods, null, encoder);
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    /** Finish a live memory stream or write a complete offline profile. */
    public synchronized void writeMemory(MemoryProfile profile) throws IOException {
        if (closed) {
            throw new IOException("the recording is closed");
        }
        try {
            chunks.memory(profile, encoder);
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    /**
     * Finishes the recording: writes the header and dictionary before the chunks and
     * truncates the file to its length. Does nothing if already closed.
     * If memory metadata is missing, saves a partial recording and reports the failure.
     */
    @Override
    public synchronized void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        boolean missingInfo = chunks.memory && !chunks.memoryFinished;
        try {
            if (missingInfo) {
                // CPU chunks can reference MEM_CODE. Keep the stream readable even
                // if the agent couldn't supply the mapping table or inline scopes.
                chunks.memory(new MemoryProfile("memory metadata unavailable", List.of(),
                        "incomplete=true metadataMissing=true", List.of(), List.of(), List.of()), encoder);
            }
            int end = encoder.position();
            // Encoded after the chunks first, only to learn its length.
            chunks.prefix(environment, encoder);
            int length = encoder.position() - end;
            // Move the chunks up from the end, a block at a time, so nothing is overwritten
            // before it has been moved; the prefix encoded after them is overwritten.
            ByteBuffer mapped = encoder.buffer();
            byte[] block = new byte[Math.min(MOVE_BLOCK, Math.max(end, 1))];
            for (int to = end; to > 0; ) {
                int size = Math.min(block.length, to);
                int from = to - size;
                mapped.get(from, block, 0, size);
                mapped.put(from + length, block, 0, size);
                to = from;
            }
            encoder.position(0);
            chunks.prefix(environment, encoder);
            ((MappedByteBuffer) encoder.buffer()).force();
            // Nothing uses the mapping once closed.
            Unmapper.unmap(encoder.buffer());
            channel.truncate(end + length);
            if (missingInfo) {
                throw new IOException("missing memory stream metadata, saved a partial recording");
            }
        } catch (UncheckedIOException e) {
            throw e.getCause();
        } finally {
            channel.close();
        }
    }

    /** Writes {@code recording} to {@code file}, replacing it, through a mapping. */
    public static void write(Recording recording, Path file) throws IOException {
        try (RecordingWriter writer = open(file, recording.environment())) {
            for (Window window : recording.windows()) {
                writer.write(window);
            }
            if (recording.memory() != null) writer.writeMemory(recording.memory());
        }
    }

    /**
     * Writes {@code recording} to {@code out}, which is left open. The same bytes as
     * {@link #write(Recording, Path)}, encoded on the heap.
     *
     * @throws IllegalArgumentException if a counter offset isn't a multiple of the
     *     instruction size, or a string contains U+0000
     */
    public static void write(Recording recording, OutputStream out) throws IOException {
        Chunks chunks = new Chunks(recording.environment().instructionSizeShift());
        Encoder body = Encoder.onHeap(1 << 16);
        Encoder prefix = Encoder.onHeap(1 << 12);
        try {
            for (Window window : recording.windows()) {
                chunks.encode(window, body);
            }
            if (recording.memory() != null) chunks.memory(recording.memory(), body);
            chunks.prefix(recording.environment(), prefix);
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
        prefix.writeTo(out);
        body.writeTo(out);
        out.flush();
    }

    /**
     * Encodes chunks, assigning dictionary codes (dense from 0, in the order strings are
     * first met) and remembering which compilations' code has been written, then the
     * magic, version, header and dictionary that go before them.
     */
    private static final class Chunks {
        private final int shift;
        private final Map<String, Integer> codes = new HashMap<>();
        // The strings by code, so in code order.
        private final List<String> strings = new ArrayList<>();
        private final Set<CompilationKey> codeWritten = new HashSet<>();
        // What the window being encoded added, undone if it fails.
        private final List<CompilationKey> codeAdded = new ArrayList<>();
        private final CompilationKey probe = new CompilationKey(0, 0);

        Chunks(int shift) {
            this.shift = shift;
        }

        // Appends one CHUNK section. A window that fails to encode leaves no trace: the
        // position goes back to where it began, and its strings and code are forgotten.
        void encode(Window window, Encoder out) {
            int start = out.position();
            int stringsBefore = strings.size();
            codeAdded.clear();
            try {
                int lengthAt = out.beginSection(RecordingFormat.CHUNK);
                out.writeUnsigned(window.startNanos(), "window start");
                out.writeUnsigned(window.endNanos(), "window end");
                out.writeVarint(window.compiled());
                out.writeVarint(window.interpreted());
                out.writeVarint(window.stub());
                out.writeVarint(window.nativeCode());
                out.writeVarint(window.unknown());
                List<MethodRecord> methods = window.methods();
                out.writeVarint(methods.size());
                for (int i = 0; i < methods.size(); i++) {
                    writeMethod(methods.get(i), out);
                }
                out.endSection(lengthAt);
            } catch (RuntimeException e) {
                rollback(out, start, stringsBefore);
                throw e;
            }
        }

        private void rollback(Encoder out, int start, int stringsBefore) {
            out.position(start);
            while (strings.size() > stringsBefore) {
                codes.remove(strings.remove(strings.size() - 1));
            }
            for (int i = 0; i < codeAdded.size(); i++) {
                codeWritten.remove(codeAdded.get(i));
            }
        }

        private boolean memory;
        private boolean memoryFinished;

        void batch(ByteBuffer batch, Encoder out) {
            checkMemoryOpen();
            int length = batch.remaining();
            MemoryProfile.checkBatch(length);
            out.ensure(length + 6);
            int at = out.beginSection(RecordingFormat.MEM_BATCH);
            out.buffer().put(out.position(), batch, batch.position(), length);
            out.position(out.position() + length);
            out.endSection(at);
            memory = true;
        }

        private void checkMemoryOpen() {
            if (memoryFinished) {
                throw new IllegalStateException("the memory stream is finished");
            }
        }

        void memory(MemoryProfile profile, Encoder out) {
            appendMemory(profile.methods(), profile, out);
        }

        // A live window supplies just its methods. The final call also supplies MEM_INFO.
        void appendMemory(List<MethodRecord> methods, MemoryProfile profile, Encoder out) {
            checkMemoryOpen();
            int start = out.position();
            int stringsBefore = strings.size();
            boolean hadMemory = memory;
            codeAdded.clear();
            try {
                if (profile != null) {
                    for (byte[] bytes : profile.batches()) {
                        batch(ByteBuffer.wrap(bytes), out);
                    }
                }
                if (!methods.isEmpty()) {
                    int at = out.beginSection(RecordingFormat.MEM_CODE);
                    out.writeVarint(methods.size());
                    for (MethodRecord method : methods) {
                        writeMethod(method, out);
                    }
                    out.endSection(at);
                    memory = true;
                }
                if (profile != null) {
                    writeMemoryInfo(profile, out);
                    memoryFinished = true;
                }
            } catch (RuntimeException e) {
                rollback(out, start, stringsBefore);
                memory = hadMemory;
                throw e;
            }
        }

        private void writeMemoryInfo(MemoryProfile profile, Encoder out) {
            int at = out.beginSection(RecordingFormat.MEM_INFO);
            out.writeString(profile.event());
            out.writeString(profile.statistics());
            out.writeVarint(profile.mappings().size());
            for (String name : profile.mappings()) out.writeString(name);
            out.writeVarint(profile.scopes().size());
            for (String scope : profile.scopes()) out.writeString(scope);
            out.endSection(at);
            memory = true;
        }

        void prefix(Environment environment, Encoder out) {
            out.writeBytes(RecordingFormat.MAGIC);
            out.writeVarint(RecordingFormat.MAJOR_VERSION);
            out.writeVarint(memory ? RecordingFormat.MINOR_VERSION : 1);
            int header = out.beginSection(RecordingFormat.HEADER);
            writeHeader(environment, out);
            out.endSection(header);
            int dictionary = out.beginSection(RecordingFormat.DICTIONARY);
            out.writeVarint(strings.size());
            for (int i = 0; i < strings.size(); i++) {
                out.writeString(strings.get(i));
            }
            out.endSection(dictionary);
        }

        // Strings are written when closing, so they are checked here, while the window can
        // still be refused.
        private int code(String string) {
            Integer code = codes.get(string);
            if (code != null) {
                return code;
            }
            if (string.indexOf('\0') >= 0) {
                throw new IllegalArgumentException("strings can't contain U+0000: " + string.replace('\0', '?'));
            }
            int next = strings.size();
            codes.put(string, next);
            strings.add(string);
            return next;
        }

        private void writeMethod(MethodRecord method, Encoder out) {
            out.writeVarint(method.profileLength());
            out.writeVarint(method.codeBegin());
            out.writeVarint(method.count());
            out.writeZigzag(method.compileId());
            out.writeVarint(method.headerOffset());
            out.writeVarint(method.codeSize());
            out.writeZigzag(method.compLevel());
            out.writeVarint(code(method.classSignature()));
            out.writeVarint(code(method.methodName()));
            out.writeVarint(code(method.methodSignature()));

            boolean writeCode = false;
            if (method.code() != null) {
                // Looked up with a reused key, so a key is only allocated for new code.
                probe.codeBegin = method.codeBegin();
                probe.compileId = method.compileId();
                if (!codeWritten.contains(probe)) {
                    CompilationKey key = new CompilationKey(method.codeBegin(), method.compileId());
                    codeWritten.add(key);
                    codeAdded.add(key);
                    writeCode = true;
                }
            }
            int flags = (method.missingCounts() ? RecordingFormat.MISSING_COUNTS : 0)
                    | (writeCode ? RecordingFormat.CODE_FOLLOWS : 0);
            out.writeVarint(flags);

            int[] offsets = method.pcOffsets();
            int[] counts = method.counts();
            int misaligned = (1 << shift) - 1;
            out.writeVarint(offsets.length);
            int previous = 0;
            for (int i = 0; i < offsets.length; i++) {
                if ((offsets[i] & misaligned) != 0) {
                    throw new IllegalArgumentException("PC offset " + offsets[i] + " in " + method.name()
                            + " isn't a multiple of the instruction size, " + (1 << shift));
                }
                out.writeVarint((offsets[i] - previous) >>> shift);
                out.writeVarint(counts[i]);
                previous = offsets[i];
            }
            if (writeCode) {
                out.writeBytes(method.code());
            }
        }
    }

    private static void writeHeader(Environment environment, Encoder out) {
        out.writeUnsigned(environment.createdNanos(), "created");
        out.writeString(environment.osName());
        out.writeString(environment.osVersion());
        out.writeString(environment.osArch());
        out.writeString(environment.libc());
        out.writeUnsigned(environment.cpuCount(), "cpu count");
        out.writeString(environment.vmName());
        out.writeString(environment.vmVendor());
        out.writeString(environment.vmVersion());
        out.writeUnsigned(environment.javaFeatureVersion(), "java feature version");
        out.writeString(environment.gc());
        out.writeUnsigned(environment.maxHeap(), "max heap");
        out.writeVarint(environment.instructionSizeShift());
        out.writeVarint(environment.flags().size());
        List<Environment.VmFlag> flags = environment.flags();
        for (int i = 0; i < flags.size(); i++) {
            out.writeString(flags.get(i).name());
            out.writeString(flags.get(i).value());
        }
        out.writeString(environment.cpu());
        out.writeString(environment.cpuName());
    }

    // A compilation: its code's address and compile id. Mutable only so a lookup can reuse
    // one; a key in a set is never changed.
    private static final class CompilationKey {
        long codeBegin;
        int compileId;

        CompilationKey(long codeBegin, int compileId) {
            this.codeBegin = codeBegin;
            this.compileId = compileId;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof CompilationKey that && codeBegin == that.codeBegin && compileId == that.compileId;
        }

        @Override
        public int hashCode() {
            return Long.hashCode(codeBegin) * 31 + compileId;
        }
    }
}
