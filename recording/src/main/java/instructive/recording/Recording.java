package instructive.recording;

import java.util.List;
import java.util.Objects;

/**
 * Everything in a recording file: where it was made and each window's sampled methods.
 * {@link RecordingWriter} writes one and {@link RecordingReader} reads it back; the format
 * is specified in {@code recording/FORMAT.md}.
 */
public record Recording(Environment environment, List<Window> windows, MemoryProfile memory) {
    public Recording(Environment environment, List<Window> windows) {
        this(environment, windows, null);
    }

    public Recording {
        Objects.requireNonNull(environment, "environment");
        windows = List.copyOf(windows);
    }
}
