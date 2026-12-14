package instructive.recording;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.function.Consumer;

/** Independent memory stream. No memory samples are added to the CPU windows.
 * Batches are decoded lazily, in drain order, not necessarily in timestamp order. */
public record MemoryProfile(String event, List<String> mappings, String statistics,
                            List<MethodRecord> methods, List<String> scopes, List<byte[]> batches) {
    public static final int RECORD_BYTES = 72;
    public static final int MAX_BATCH = RECORD_BYTES * 4096;
    public static final int EXACT = 1, ADDRESS = 2, SPE = 4, RAW = 8, STORE = 16, LOAD = 32, FILE_OFFSET = 64;

    public MemoryProfile {
        mappings = List.copyOf(mappings);
        methods = List.copyOf(methods);
        scopes = List.copyOf(scopes);
        batches = List.copyOf(batches);
        for (byte[] b : batches) checkBatch(b.length);
    }

    static void checkBatch(int size) {
        if (size < 0 || size > MAX_BATCH || size % RECORD_BYTES != 0)
            throw new IllegalArgumentException("Invalid memory batch size " + size);
    }

    /** Older recordings report a payload cutoff only through budgetDrops. */
    public boolean incomplete() {
        return statistics.contains("incomplete=true") || statistics.matches(".*\\bbudgetDrops=[1-9].*");
    }

    /** Loss can be uneven across threads even when sampling ran to completion. */
    public boolean hasLoss() {
        return statistics.matches(".*\\b(lost|dropped|throttles|failedOpens|peakUncovered|auxTruncated|auxCollisions)=[1-9].*");
    }

    /** For native mappings pc is a file offset. For compiled code it is the sampled IP. */
    public record Sample(long time, long pc, long address, long source, long weight, long codeBegin,
                         int tid, int cpu, int compileId, int flags, int dataMap, int codeMap) {
        public boolean has(int flag) { return (flags & flag) != 0; }
        public long latency() { return weight & 0xffff_ffffL; }
    }

    public void forEach(Consumer<Sample> consumer) {
        for (byte[] batch : batches) {
            ByteBuffer b = ByteBuffer.wrap(batch).order(ByteOrder.LITTLE_ENDIAN);
            while (b.hasRemaining()) {
                consumer.accept(new Sample(b.getLong(), b.getLong(), b.getLong(), b.getLong(),
                        b.getLong(), b.getLong(), b.getInt(), b.getInt(), b.getInt(), b.getInt(),
                        b.getInt(), b.getInt()));
            }
        }
    }
}
