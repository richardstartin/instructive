package instructive.recording;

import java.nio.charset.StandardCharsets;

/** Constants of the recording format, specified in {@code recording/FORMAT.md}. */
public final class RecordingFormat {
    /** The 8 bytes every recording starts with. */
    static final byte[] MAGIC = "INSTRUCT".getBytes(StandardCharsets.US_ASCII);

    /** The major version written; readers reject any other. */
    public static final int MAJOR_VERSION = 1;

    /**
     * Highest supported minor version. CPU-only writers use 1 (CPU identification
     * and name in HEADER). Version 2 adds an optional memory stream.
     */
    public static final int MINOR_VERSION = 2;

    static final int MEM_BATCH = 0x04;
    static final int MEM_CODE = 0x05;
    static final int MEM_INFO = 0x06;

    static final int HEADER = 0x01;
    static final int DICTIONARY = 0x02;
    static final int CHUNK = 0x03;

    /** Method record flag: some samples aren't in the counters. */
    static final int MISSING_COUNTS = 1;

    /** Method record flag: {@code code_size} bytes of code follow the counters. */
    static final int CODE_FOLLOWS = 1 << 1;

    private RecordingFormat() {}
}
