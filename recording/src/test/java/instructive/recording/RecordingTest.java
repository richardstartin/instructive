package instructive.recording;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RecordingTest {
    private static Environment environment(int shift) {
        return new Environment(1_764_720_000_123_456_789L, "Linux", "6.8.0", shift == 2 ? "aarch64" : "amd64",
                "glibc 2.35", 8, "OpenJDK 64-Bit Server VM", "Eclipse Adoptium", "21.0.5+11-LTS", 21, "G1",
                4L << 30, shift, List.of(new Environment.VmFlag("UseCompressedOops", "true"),
                        new Environment.VmFlag("G1HeapRegionSize", "1048576")),
                shift == 2 ? "arm 0x41:0xd0c" : "x86 AuthenticAMD 25 1 1",
                shift == 2 ? "" : "AMD EPYC 7763 64-Core Processor");
    }

    private static MethodRecord method(String name, long address, int compileId, int[] offsets, int[] counts,
            byte[] code) {
        long count = Arrays.stream(counts).asLongStream().sum() + 1;
        return new MethodRecord(0x200, address, count, compileId, 0x80, 0x1c0, 4, "Lcom/example/Vec;", name, "([II)V",
                false, offsets, counts, code);
    }

    private static byte[] write(Recording recording) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        RecordingWriter.write(recording, out);
        return out.toByteArray();
    }

    private static Recording read(byte[] bytes) throws IOException {
        return RecordingReader.read(new ByteArrayInputStream(bytes));
    }

    private static byte[] code(int size, int seed) {
        byte[] code = new byte[size];
        for (int i = 0; i < size; i++) {
            code[i] = (byte) (i * 31 + seed);
        }
        return code;
    }

    @Test
    void roundTrips() throws IOException {
        byte[] code = code(0x1c0, 1);
        MethodRecord add = method("add", 0xffff_8000_1234_5000L, 1234, new int[] {0x40, 0x44, 0x4c, 0x1a0},
                new int[] {3, 70_000, 1, 9}, code);
        MethodRecord sum = new MethodRecord(0x100, 0xffff_8000_1234_9000L, 5, -1, 0x80, 0xf0, -1, "Lcom/example/Vec;",
                "sum", "", true, new int[0], new int[0], null);
        Window first = new Window(10, 20, 100, 5, 4, 3, 0, List.of(add, sum));
        Window second = new Window(20, 30, 0, 0, 0, 0, 7, List.of());
        Recording recording = new Recording(environment(2), List.of(first, second));
        assertEquals(recording, read(write(recording)));
    }

    // The worked example in recording/FORMAT.md: PCs at +0x40, +0x44, +0x4c and +0x1a0.
    @Test
    void writesCounterOffsetsAsInstructionDeltas() throws IOException {
        int[] offsets = {0x40, 0x44, 0x4c, 0x1a0};
        int[] counts = {1, 2, 3, 4};
        byte[] aarch64 = write(new Recording(environment(2),
                List.of(new Window(0, 0, 0, 0, 0, 0, 0, List.of(method("m", 0x1000, 1, offsets, counts, null))))));
        assertTrue(contains(aarch64, new byte[] {0, 4, 0x10, 1, 0x01, 2, 0x02, 3, 0x55, 4}), "AArch64 pairs");
        byte[] x86 = write(new Recording(environment(0),
                List.of(new Window(0, 0, 0, 0, 0, 0, 0, List.of(method("m", 0x1000, 1, offsets, counts, null))))));
        // 0x154 is a two-byte varint, 0xd4 0x02.
        assertTrue(contains(x86, new byte[] {0, 4, 0x40, 1, 0x04, 2, 0x08, 3, (byte) 0xd4, 0x02, 4}), "x86-64 pairs");
    }

    @Test
    void rejectsMisalignedOffsets() {
        Recording recording = new Recording(environment(2), List.of(new Window(0, 0, 0, 0, 0, 0, 0,
                List.of(method("m", 0x1000, 1, new int[] {0x41}, new int[] {1}, null)))));
        assertThrows(IllegalArgumentException.class, () -> write(recording));
    }

    @Test
    void refusedMemorySectionsLeaveNoSamplesStringsOrCode(@TempDir Path directory) throws IOException {
        var file = directory.resolve("refused.rec");
        var good = method("first", 0x4000, 1, new int[0], new int[0], code(0x1c0, 1));
        var bad = method("second", 0x6000, 2, new int[]{3}, new int[]{1}, code(0x1c0, 2));
        var batch = new byte[MemoryProfile.RECORD_BYTES];
        var invalid = new MemoryProfile("bad\0event", List.of(), "", List.of(good), List.of(), List.of(batch));
        var profile = new MemoryProfile("event", List.of(), "", List.of(good), List.of(), List.of(batch));
        try (var writer = RecordingWriter.create(file, environment(2))) {
            assertThrows(IllegalArgumentException.class, () -> writer.writeMemoryMethods(List.of(good, bad)));
            assertThrows(IllegalArgumentException.class, () -> writer.writeMemory(invalid));
            writer.writeMemory(profile);
            assertThrows(IllegalStateException.class, () -> writer.writeMemory(profile));
            assertThrows(IllegalStateException.class, () -> writer.writeMemory(ByteBuffer.wrap(batch)));
        }
        assertArrayEquals(write(new Recording(environment(2), List.of(), profile)), Files.readAllBytes(file));
    }

    @Test
    void cpuReaderFindsCodeFirstWrittenByMemory(@TempDir Path directory) throws IOException {
        var file = directory.resolve("shared.rec");
        var method = method("shared", 0x4000, 1, new int[0], new int[0], code(0x1c0, 1));
        var window = new Window(0, 1, 1, 0, 0, 0, 0, List.of(method));
        try (var writer = RecordingWriter.create(file, environment(2))) {
            writer.writeMemory(ByteBuffer.allocateDirect(MemoryProfile.RECORD_BYTES));
            writer.writeMemoryMethods(List.of(method));
            writer.write(window);
            writer.writeMemory(new MemoryProfile("event", List.of(), "", List.of(), List.of(), List.of()));
        }
        assertEquals(new Recording(environment(2), List.of(window)), RecordingReader.readCpu(file));
    }

    @Test
    void refusedBatchStillAllowsFinalCpuWindowAndMemoryCode(@TempDir Path directory) throws IOException {
        var file = directory.resolve("partial.rec");
        var method = method("onlyMemory", 0x4000, 1, new int[0], new int[0], code(0x1c0, 1));
        var window = new Window(0, 1, 0, 1, 0, 0, 0, List.of());
        var batch = ByteBuffer.allocateDirect(MemoryProfile.RECORD_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        batch.putLong(8, 0x4020).putLong(40, 0x4000).putInt(56, 1).putInt(60, MemoryProfile.LOAD);
        try (var writer = RecordingWriter.create(file, environment(2))) {
            writer.writeMemory(batch);
            assertThrows(IllegalArgumentException.class, () -> writer.writeMemory(ByteBuffer.allocate(1)));
            writer.write(window);
            writer.writeMemoryMethods(List.of(method));
            writer.writeMemory(new MemoryProfile("event", List.of(), "incomplete=true", List.of(), List.of(), List.of()));
        }
        var recording = RecordingReader.read(file);
        assertEquals(List.of(window), recording.windows());
        assertEquals(List.of(method), recording.memory().methods());
        assertEquals(1, recording.memory().batches().size());
        assertEquals("incomplete=true", recording.memory().statistics());
    }

    @Test
    void missingMemoryMetadataPreservesCpuWindowsAndSharedCode(@TempDir Path directory) throws IOException {
        var file = directory.resolve("unfinished.rec");
        var writer = RecordingWriter.create(file, environment(0));
        var method = method("shared", 0x4000, 1, new int[0], new int[0], code(0x1c0, 1));
        var window = new Window(0, 1, 1, 0, 0, 0, 0, List.of(method));
        writer.writeMemory(ByteBuffer.allocateDirect(MemoryProfile.RECORD_BYTES));
        writer.writeMemoryMethods(List.of(method));
        writer.write(window);
        var invalid = new MemoryProfile("bad\0metadata", List.of(), "", List.of(), List.of(), List.of());
        assertThrows(IllegalArgumentException.class, () -> writer.writeMemory(invalid));
        assertThrows(IOException.class, writer::close);
        assertEquals(new Recording(environment(0), List.of(window)), RecordingReader.readCpu(file));
        var partial = RecordingReader.read(file).memory();
        assertTrue(partial.incomplete());
        assertEquals(1, partial.batches().size());
        assertTrue(partial.mappings().isEmpty());
    }

    @Test
    void distinguishesPartialCoverageFromAnEarlyStop() {
        var complete = new MemoryProfile("pmu", List.of(), "lost=0 dropped=0 peakUncovered=0 budgetDrops=0",
                List.of(), List.of(), List.of());
        assertFalse(complete.incomplete());
        assertFalse(complete.hasLoss());
        for (String stats : List.of("lost=3", "dropped=5", "peakUncovered=7", "failedOpens=1",
                "throttles=1", "auxCollisions=2", "auxTruncated=1")) {
            var partial = new MemoryProfile("pmu", List.of(), stats, List.of(), List.of(), List.of());
            assertTrue(partial.hasLoss());
            assertFalse(partial.incomplete());
        }
        for (String stats : List.of("budgetDrops=4096", "budgetDrops=0 incomplete=true")) {
            assertTrue(new MemoryProfile("pmu", List.of(), stats, List.of(), List.of(), List.of()).incomplete());
        }
    }

    @Test
    void memoryBatchesRemainSeparateFromCpuWindows(@TempDir Path directory) throws IOException {
        for (int shift : List.of(0, 2)) {
            var code = method("onlyMemory", 0x4000, 11, new int[0], new int[0], code(0x1c0, 2));
            var buffer = ByteBuffer.allocate(MemoryProfile.RECORD_BYTES)
                    .order(ByteOrder.LITTLE_ENDIAN);
            buffer.putLong(42).putLong(0x4020).putLong(0).putLong(0x1a51081042L).putLong(0x123400000190L)
                    .putLong(0x4000).putInt(1001).putInt(3).putInt(11).putInt(35).putInt(1).putInt(0);
            var memory = new MemoryProfile("pmu", List.of("?", "heap"), "lost=2", List.of(code),
                    List.of("inline"), List.of(buffer.array()));
            var recording = new Recording(environment(shift), List.of(), memory);
            byte[] bytes = write(recording);
            assertEquals(2, bytes[9]);
            var copy = read(bytes);
            assertTrue(copy.windows().isEmpty());
            assertEquals(List.of(code), copy.memory().methods());
            var samples = new ArrayList<MemoryProfile.Sample>();
            copy.memory().forEach(samples::add);
            assertEquals(1, samples.size());
            assertEquals(400, samples.get(0).latency());
            assertEquals(32, samples.get(0).pc() - samples.get(0).codeBegin());
            var file = directory.resolve("test-" + shift);
            RecordingWriter.write(copy, file);
            assertArrayEquals(bytes, Files.readAllBytes(file));
            assertThrows(RecordingFormatException.class, () -> read(Arrays.copyOf(bytes, lastSectionStart(bytes))));
            assertThrows(IllegalArgumentException.class, () -> MemoryProfile.checkBatch(71));
        }
    }

    @Test
    void writesFileLayout() throws IOException {
        Recording recording = new Recording(environment(2), List.of(new Window(5, 6, 1, 0, 0, 0, 0,
                List.of(method("m", 0x1000, 1, new int[] {0}, new int[] {1}, null)))));
        byte[] bytes = write(recording);
        assertArrayEquals("INSTRUCT".getBytes(StandardCharsets.US_ASCII), Arrays.copyOf(bytes, 8));
        assertEquals(RecordingFormat.MAJOR_VERSION, bytes[8]);
        assertEquals(1, bytes[9], "CPU-only files must remain readable by 1.1 tools");
        assertEquals(RecordingFormat.HEADER, bytes[10]);
        // The dictionary: its length, 28, as a varint padded to 5 bytes, then 3 strings, the
        // class signature first.
        byte[] dictionary = {RecordingFormat.DICTIONARY, (byte) (28 | 0x80), (byte) 0x80, (byte) 0x80, (byte) 0x80, 0, 3};
        int at = indexOf(bytes, dictionary);
        assertTrue(at > 10, "dictionary after the header");
        assertEquals("Lcom/example/Vec;", new String(bytes, at + 7, 17, StandardCharsets.UTF_8));
        assertEquals(RecordingFormat.CHUNK, bytes[at + 6 + 28]);
    }

    @Test
    void writesEachStringOnce() throws IOException {
        MethodRecord a = method("same", 0x1000, 1, new int[0], new int[0], null);
        MethodRecord b = method("same", 0x2000, 2, new int[0], new int[0], null);
        byte[] bytes = write(new Recording(environment(0), List.of(new Window(0, 0, 0, 0, 0, 0, 0, List.of(a, b)))));
        assertEquals(1, occurrences(bytes, "Lcom/example/Vec;\0".getBytes(StandardCharsets.UTF_8)));
        assertEquals(1, occurrences(bytes, "same\0".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void writesCodeOncePerCompilation() throws IOException {
        byte[] code = code(0x1c0, 7);
        MethodRecord first = method("m", 0x1000, 9, new int[] {4}, new int[] {1}, code);
        MethodRecord again = method("m", 0x1000, 9, new int[] {8}, new int[] {2}, code);
        MethodRecord recompiled = method("m", 0x1000, 10, new int[] {8}, new int[] {2}, code(0x1c0, 8));
        MethodRecord uncaptured = method("m", 0x1000, 9, new int[] {12}, new int[] {3}, null);
        Recording recording = new Recording(environment(2), List.of(
                new Window(0, 1, 0, 0, 0, 0, 0, List.of(first)),
                new Window(1, 2, 0, 0, 0, 0, 0, List.of(again, recompiled, uncaptured))));
        byte[] bytes = write(recording);
        assertEquals(1, occurrences(bytes, code), "the same compilation's code is written once");
        Recording read = read(bytes);
        assertArrayEquals(code, read.windows().get(1).methods().get(0).code());
        assertArrayEquals(code(0x1c0, 8), read.windows().get(1).methods().get(1).code());
        // Restored from the earlier record.
        assertArrayEquals(code, read.windows().get(1).methods().get(2).code());
    }

    @Test
    void keepsMissingCode() throws IOException {
        MethodRecord method = method("m", 0x1000, 9, new int[] {4}, new int[] {1}, null);
        Recording read = read(write(new Recording(environment(2),
                List.of(new Window(0, 1, 0, 0, 0, 0, 0, List.of(method))))));
        assertNull(read.windows().get(0).methods().get(0).code());
    }

    @Test
    void skipsUnknownSections() throws IOException {
        Recording recording = new Recording(environment(2), List.of(new Window(0, 1, 2, 0, 0, 0, 0,
                List.of(method("m", 0x1000, 9, new int[] {4}, new int[] {1}, null)))));
        byte[] bytes = write(recording);
        // An experimental section, 0x80, with 3 bytes of payload, before the chunk.
        int chunk = indexOf(bytes, new byte[] {RecordingFormat.CHUNK});
        int at = lastSectionStart(bytes);
        byte[] extended = new byte[bytes.length + 5];
        System.arraycopy(bytes, 0, extended, 0, at);
        System.arraycopy(new byte[] {(byte) 0x80, 3, 1, 2, 3}, 0, extended, at, 5);
        System.arraycopy(bytes, at, extended, at + 5, bytes.length - at);
        assertTrue(chunk > 0);
        assertEquals(recording, read(extended));
    }

    @Test
    void rejectsTruncatedFiles() throws IOException {
        byte[] bytes = write(new Recording(environment(2), List.of(new Window(0, 1, 2, 0, 0, 0, 0,
                List.of(method("m", 0x1000, 9, new int[] {4}, new int[] {1}, code(0x1c0, 1)))))));
        for (int length : new int[] {0, 7, 9, 12, bytes.length / 2, bytes.length - 1}) {
            byte[] truncated = Arrays.copyOf(bytes, length);
            assertThrows(RecordingFormatException.class, () -> read(truncated), "truncated to " + length);
        }
    }

    @Test
    void rejectsOtherVersions() throws IOException {
        byte[] bytes = write(new Recording(environment(2), List.of()));
        byte[] major = bytes.clone();
        major[8] = 2;
        assertThrows(RecordingFormatException.class, () -> read(major));
        byte[] minor = bytes.clone();
        minor[9] = RecordingFormat.MINOR_VERSION + 1;
        assertThrows(RecordingFormatException.class, () -> read(minor));
        byte[] magic = bytes.clone();
        magic[0] = 'X';
        assertThrows(RecordingFormatException.class, () -> read(magic));
    }

    // 1.0 had no CPU fields at the end of the HEADER.
    @Test
    void readsVersion1_0() throws IOException {
        Environment current = environment(2);
        Environment unknownCpu = new Environment(current.createdNanos(), current.osName(), current.osVersion(),
                current.osArch(), current.libc(), current.cpuCount(), current.vmName(), current.vmVendor(),
                current.vmVersion(), current.javaFeatureVersion(), current.gc(), current.maxHeap(),
                current.instructionSizeShift(), current.flags());
        Recording recording = new Recording(unknownCpu, List.of(new Window(0, 1, 2, 0, 0, 0, 0,
                List.of(method("m", 0x1000, 9, new int[] {4}, new int[] {1}, null)))));
        byte[] bytes = write(recording);
        // The header's length is a 5-byte varint at 11; its last two bytes are the empty
        // strings 1.1 added.
        int length = (bytes[11] & 0x7f) | (bytes[12] & 0x7f) << 7;
        int end = 16 + length;
        assertEquals(0, bytes[end - 1]);
        assertEquals(0, bytes[end - 2]);
        byte[] old = new byte[bytes.length - 2];
        System.arraycopy(bytes, 0, old, 0, end - 2);
        System.arraycopy(bytes, end, old, end - 2, bytes.length - end);
        old[9] = 0;
        old[11] = (byte) (((length - 2) & 0x7f) | 0x80);
        old[12] = (byte) (((length - 2) >> 7 & 0x7f) | 0x80);
        assertEquals(recording, read(old));
    }

    @Test
    void encodesUtf8() throws IOException {
        // A supplementary character is 4 bytes of UTF-8, not a pair of 3-byte surrogates.
        MethodRecord method = new MethodRecord(4, 0x1000, 1, 1, 0, 4, 1, "Lcom/example/été;", "😀", "()V",
                false, new int[0], new int[0], null);
        byte[] bytes = write(new Recording(environment(2), List.of(new Window(0, 1, 0, 0, 0, 0, 0, List.of(method)))));
        assertEquals(1, occurrences(bytes, new byte[] {(byte) 0xf0, (byte) 0x9f, (byte) 0x98, (byte) 0x80, 0}));
        assertEquals(method, read(bytes).windows().get(0).methods().get(0));
    }

    @Test
    void mappedFileHasTheStreamsBytes(@TempDir Path directory) throws IOException {
        // Enough windows, with code, to grow a 1 KiB mapping several times.
        List<Window> windows = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            windows.add(new Window(i, i + 1, i, 0, 0, 0, 0, List.of(
                    method("m" + i, 0x1000L * (i % 5), i % 5, new int[] {4, 8 * i + 8}, new int[] {1, i + 1},
                            code(0x1c0, i % 5)),
                    method("shared", 0x9000, 77, new int[] {0}, new int[] {i + 1}, null))));
        }
        Recording recording = new Recording(environment(2), windows);
        Path file = directory.resolve("mapped.rec");
        try (RecordingWriter writer = RecordingWriter.open(file, recording.environment(), 1024)) {
            for (Window window : windows) {
                writer.write(window);
            }
        }
        assertArrayEquals(write(recording), Files.readAllBytes(file), "truncated to the recording's length");
        assertEquals(recording.windows().size(), RecordingReader.read(file).windows().size());

        RecordingWriter.write(recording, file);
        assertArrayEquals(write(recording), Files.readAllBytes(file));
    }

    @Test
    void mappedFileWithNoWindows(@TempDir Path directory) throws IOException {
        Path file = directory.resolve("empty.rec");
        RecordingWriter.open(file, environment(0)).close();
        assertEquals(new Recording(environment(0), List.of()), RecordingReader.read(file));
    }

    @Test
    void refusedWindowLeavesNoTrace(@TempDir Path directory) throws IOException {
        Path file = directory.resolve("refused.rec");
        Window good = new Window(0, 1, 0, 0, 0, 0, 0, List.of(method("good", 0x1000, 1, new int[] {4}, new int[] {1},
                null)));
        Window bad = new Window(1, 2, 0, 0, 0, 0, 0, List.of(method("bad", 0x2000, 2, new int[] {0}, new int[] {1},
                code(0x1c0, 3)), method("misaligned", 0x3000, 3, new int[] {2}, new int[] {1}, null)));
        try (RecordingWriter writer = RecordingWriter.open(file, environment(2))) {
            writer.write(good);
            assertThrows(IllegalArgumentException.class, () -> writer.write(bad));
            writer.write(good);
        }
        Recording read = RecordingReader.read(file);
        assertEquals(new Recording(environment(2), List.of(good, good)), read);
        assertEquals(0, occurrences(Files.readAllBytes(file), "bad\0".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void createRefusesAnExistingFile(@TempDir Path directory) throws IOException {
        Path file = directory.resolve("taken.rec");
        Files.writeString(file, "taken");
        assertThrows(FileAlreadyExistsException.class, () -> RecordingWriter.create(file, environment(0)));
        assertEquals("taken", Files.readString(file));
        Path fresh = directory.resolve("fresh.rec");
        RecordingWriter.create(fresh, environment(0)).close();
        assertEquals(new Recording(environment(0), List.of()), RecordingReader.read(fresh));
    }

    @Test
    void zigzagsSignedFields() {
        Encoder encoder = Encoder.onHeap(1);
        encoder.writeZigzag(-1);
        encoder.writeZigzag(1);
        encoder.writeZigzag(Integer.MIN_VALUE);
        assertArrayEquals(new byte[] {1, 2, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, 0x0f},
                encoder.toByteArray());
    }

    @Test
    void encodesStringsAsStringGetBytesDoes() {
        // ASCII, 2- and 3-byte characters, a pair, and lone surrogates (both become '?').
        for (String string : List.of("", "Ljava/lang/String;", "été", "日本", "😀x", "a\uD800b", "\uDC00", "x\uD83D")) {
            Encoder encoder = Encoder.onHeap(1);
            encoder.writeString(string);
            byte[] expected = Arrays.copyOf(string.getBytes(StandardCharsets.UTF_8), string.getBytes(StandardCharsets.UTF_8).length + 1);
            assertArrayEquals(expected, encoder.toByteArray(), string);
        }
        Encoder encoder = Encoder.onHeap(16);
        assertThrows(IllegalArgumentException.class, () -> encoder.writeString("a\0b"));
        assertEquals(0, encoder.position());
    }

    @Test
    void padsSectionLengthsToFiveBytes() throws IOException {
        Encoder encoder = Encoder.onHeap(4);
        int lengthAt = encoder.beginSection(0x80);
        encoder.writeBytes(new byte[300]);
        encoder.endSection(lengthAt);
        byte[] bytes = encoder.toByteArray();
        // 300 = 0b10_0101100: 0xac, then 0x02, padded with continuation bits.
        assertArrayEquals(new byte[] {(byte) 0x80, (byte) 0xac, (byte) 0x82, (byte) 0x80, (byte) 0x80, 0},
                Arrays.copyOf(bytes, 6));
        assertEquals(306, bytes.length);
    }

    @Test
    void writingWindowsIntoTheMappingAllocatesLittle(@TempDir Path directory) throws IOException {
        com.sun.management.ThreadMXBean threads =
                (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
        MethodRecord[] methods = new MethodRecord[50];
        for (int i = 0; i < methods.length; i++) {
            int[] offsets = new int[40];
            int[] counts = new int[40];
            for (int j = 0; j < offsets.length; j++) {
                offsets[j] = 4 * (3 * j + i);
                counts[j] = 1000 + j;
            }
            methods[i] = method("m" + i, 0x10_0000L * i, i, offsets, counts, code(0x1c0, i));
        }
        Window window = new Window(1, 2, 3, 4, 5, 6, 7, List.of(methods));
        int windows = 2_000;
        try (RecordingWriter writer = RecordingWriter.open(directory.resolve("allocation.rec"), environment(2))) {
            // The first writes intern the strings and remember the code; then nothing is new.
            for (int i = 0; i < 200; i++) {
                writer.write(window);
            }
            long before = threads.getCurrentThreadAllocatedBytes();
            for (int i = 0; i < windows; i++) {
                writer.write(window);
            }
            long perWindow = (threads.getCurrentThreadAllocatedBytes() - before) / windows;
            // Each window is about 9 KiB of encoded bytes, all of it written straight into the
            // mapping: measured 0 bytes allocated per window, the bound leaving room for an
            // occasional bigger mapping.
            assertTrue(perWindow < 64, () -> perWindow + " bytes allocated per window");
        }
    }

    // The start of the last section, the chunk, found by walking the sections.
    private static int lastSectionStart(byte[] bytes) {
        int position = 10;
        int last = position;
        while (position < bytes.length) {
            last = position;
            position++;
            long length = 0;
            for (int shift = 0; ; shift += 7) {
                int b = bytes[position++] & 0xFF;
                length |= (long) (b & 0x7F) << shift;
                if ((b & 0x80) == 0) {
                    break;
                }
            }
            position += (int) length;
        }
        return last;
    }

    private static boolean contains(byte[] bytes, byte[] pattern) {
        return indexOf(bytes, pattern) >= 0;
    }

    private static int indexOf(byte[] bytes, byte[] pattern) {
        for (int i = 0; i + pattern.length <= bytes.length; i++) {
            if (Arrays.equals(bytes, i, i + pattern.length, pattern, 0, pattern.length)) {
                return i;
            }
        }
        return -1;
    }

    private static int occurrences(byte[] bytes, byte[] pattern) {
        int count = 0;
        for (int i = 0; i + pattern.length <= bytes.length; i++) {
            if (Arrays.equals(bytes, i, i + pattern.length, pattern, 0, pattern.length)) {
                count++;
            }
        }
        return count;
    }
}
