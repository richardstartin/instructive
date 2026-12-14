package instructive.agent;

import instructive.recording.MemoryProfile;
import instructive.recording.RecordingWriter;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Owned by RecordingSession under its lock. One reusable direct buffer, no Java object per sample. */
final class MemorySession {
    private static final long BYTE_LIMIT = 128L << 20;
    private final ByteBuffer batch = ByteBuffer.allocateDirect(MemoryProfile.MAX_BATCH);
    private final String event;
    private long written;
    private boolean budgetExhausted;
    private boolean disabled;
    private boolean failed;

    record Hit(int compileId, long count) {}

    static String probe() {
        return open0(1000003, 3, 0, false, true);
    }

    MemorySession(Map<String, String> options, String cpu) {
        int period = Integer.parseInt(options.getOrDefault("period", "1000003"));
        int ops = Integer.parseInt(options.getOrDefault("ops", "3"));
        int latency = Integer.parseInt(options.getOrDefault("latency", "0"));
        if (period < 1000 || ops < 1 || ops > 3 || latency < 0 || (ops == 2 && latency > 0)) {
            throw new IllegalArgumentException("invalid memory period, operation or load latency");
        }
        if ("translated".equals(cpu)) {
            throw new IllegalArgumentException("memory sampling is unavailable under translation");
        }
        event = open0(period, ops, latency, Boolean.parseBoolean(options.get("raw")), false);
    }

    void drain(RecordingWriter writer, boolean stop) throws IOException {
        if (disabled) {
            return;
        }
        int bytes = drain0(batch, stop);
        disabled = stop;
        if (bytes == 0) {
            return;
        }
        writer.writeMemory(batch.clear().limit(bytes));
        written += bytes;
        // Never start a drain whose samples and method counts might have to be discarded.
        if (!stop && BYTE_LIMIT - written < MemoryProfile.MAX_BATCH) {
            budgetExhausted = true;
            throw new IOException("memory sampling reached its 128 MiB limit");
        }
    }

    // Keep the native metadata until finish so earlier batches can still be decoded.
    void abort() {
        failed = true;
        if (!disabled) {
            abort0();
            disabled = true;
        }
    }

    Map<Long, Hit> hits() {
        long[] entries = touched0();
        Map<Long, Hit> result = new HashMap<>();
        for (int i = 0; i < entries.length; i += 3) {
            result.put(entries[i], new Hit((int) entries[i + 1], entries[i + 2]));
        }
        return result;
    }

    void finish(RecordingWriter writer) throws IOException {
        List<String> info = Arrays.asList(info0());
        String stats = info.get(0);
        if (budgetExhausted) {
            stats += " budgetExhausted=true";
        }
        if (failed) {
            stats += " incomplete=true";
        }
        writer.writeMemory(new MemoryProfile(event, info.subList(1, info.size()), stats,
                List.of(), List.of(), List.of()));
    }

    private static native String open0(int period, int operations, int latency, boolean raw, boolean probe);
    private static native int drain0(ByteBuffer buffer, boolean stop);
    private static native void abort0();
    private static native long[] touched0();
    private static native String[] info0();
    static native void close0();
}
