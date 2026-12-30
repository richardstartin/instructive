package instructive.analyse;

/**
 * Working buffers reused from one method's analysis to the next: their contents die with
 * the computation that fills them, so a method's analysis grows them to its size instead
 * of allocating them again (an arena, in a language without a collector). Only what is
 * computed and dropped within one call may live here, never anything a result keeps. Not
 * thread-safe: one belongs to one {@code Analysis}, or is made for one call.
 */
public final class Scratch {

    /** Empty buffers, grown as used. */
    public Scratch() {}

    private long[][] blockRows = new long[0][];
    private long[] bits = new long[0];

    /**
     * One bit set per block of a solve, each an array of its own: at least
     * {@code count} rows of at least {@code words} words, their first {@code words} zero;
     * valid until the next call. Rows of their own let loops over two rows index both alike,
     * which C2 vectorises (it doesn't when one is at an offset in a shared array).
     */
    long[][] blockRows(int count, int words) {
        if (blockRows.length < count) {
            blockRows = java.util.Arrays.copyOf(blockRows, Math.max(count, blockRows.length + (blockRows.length >> 1)));
        }
        for (int b = 0; b < count; b++) {
            long[] row = blockRows[b];
            if (row == null || row.length < words) {
                blockRows[b] = new long[Math.max(words, row == null ? 0 : row.length + (row.length >> 1))];
            } else {
                java.util.Arrays.fill(row, 0, words, 0);
            }
        }
        return blockRows;
    }

    // Int buffers lent to builders, several at once: a stack.
    private int[][] lent = new int[8][];
    private int free;

    /** An int buffer to build in, contents undefined; {@linkplain #giveBack give it back} when done. */
    int[] borrowInts() {
        if (free == 0) {
            return new int[256];
        }
        int[] buffer = lent[--free];
        lent[free] = null;
        return buffer;
    }

    /** Returns a buffer from {@link #borrowInts}, perhaps grown, for the next builder. */
    void giveBack(int[] buffer) {
        if (free == lent.length) {
            lent = java.util.Arrays.copyOf(lent, free * 2);
        }
        lent[free++] = buffer;
    }

    /** At least {@code length} words of a working bit set, contents undefined; valid until the next call. */
    long[] bits(int length) {
        if (bits.length < length) {
            bits = new long[Math.max(length, bits.length + (bits.length >> 1))];
        }
        return bits;
    }
}
