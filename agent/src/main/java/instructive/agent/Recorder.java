package instructive.agent;

import com.sun.management.HotSpotDiagnosticMXBean;
import com.sun.management.VMOption;
import instructive.recording.Environment;
import instructive.recording.MethodRecord;
import instructive.recording.RecordingWriter;
import instructive.recording.Window;
import java.io.Closeable;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.CharBuffer;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.ConcurrentModificationException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Records the {@link Sampler}'s windows to a file in the format of {@code recording/FORMAT.md}:
 * call {@link #capture()} at the end of each window, just before
 * {@link Sampler#resetCounts()}, and {@link #close()} when done.
 * {@link ContinuousProfiler#start(java.time.Duration, Path)} does both.
 *
 * <p>Each capture keeps the methods sampled in the window (those with a non-zero total),
 * with their non-zero per-PC counters, the strings of their names, and, the first time a
 * compilation is seen, its machine code. Nothing is disassembled or analysed. Each window
 * is written straight into the file, which is memory-mapped, so it isn't held on the
 * heap; closing writes the header and dictionary before the windows, and until then the
 * file isn't a readable recording.
 *
 * <p>Samples taken between a capture and the reset that follows it are in neither window.
 */
public final class Recorder implements Closeable {
    // Flags that change the code C2 emits, recorded whatever their origin. MaxVectorSize is
    // the width C2 vectorises for in bytes: with SVE, HotSpot sets it to the vector length
    // (and the vector length to it, if it is given smaller), which the code doesn't encode.
    static final List<String> CODE_SHAPING_FLAGS = List.of(
            "UseCondCardMark", "G1HeapRegionSize", "UseCompressedOops", "UseCompressedClassPointers",
            "ObjectAlignmentInBytes", "UseTLAB", "UseSuperWord", "DoEscapeAnalysis", "UseLSE", "UseSVE", "UseAVX",
            "MaxVectorSize", "UseVectorizedHashCodeIntrinsic", "TieredCompilation");

    private static final List<String> COLLECTORS = List.of(
            "UseG1GC:G1", "UseParallelGC:Parallel", "UseSerialGC:Serial", "UseZGC:Z", "UseShenandoahGC:Shenandoah",
            "UseEpsilonGC:Epsilon");

    private final Environment environment;
    private final RecordingWriter writer;
    // Compilations whose code has been captured, which needn't be copied again.
    private final Set<Compilation> captured = new HashSet<>();
    // Those whose code is in the window being captured; captured once it is written.
    private final Set<Compilation> capturing = new HashSet<>();
    // Dictionary strings by the sampler's codes, which stay valid while the library is
    // loaded: class signatures, method names, method signatures.
    private final List<Map<Integer, String>> strings = List.of(new HashMap<>(), new HashMap<>(), new HashMap<>());
    private long windowStart;

    /**
     * A recorder writing to {@code file}, which it creates or replaces and maps, whose first
     * window starts now.
     */
    public Recorder(Path file) throws IOException {
        this(file, true, currentEnvironment());
    }

    Recorder(Path file, boolean replace, Environment environment) throws IOException {
        windowStart = environment.createdNanos();
        this.environment = environment;
        writer = replace ? RecordingWriter.open(file, environment) : RecordingWriter.create(file, environment);
    }

    /**
     * A recorder writing to {@code file}, which it creates and maps, whose first window
     * starts now.
     *
     * @throws java.nio.file.FileAlreadyExistsException if {@code file} exists; it is left
     *     as it is
     */
    public static Recorder create(Path file) throws IOException {
        return new Recorder(file, false, currentEnvironment());
    }

    /** Where this recording is being made. */
    public Environment environment() {
        return environment;
    }

    /** Where a recording made now would say it was made. */
    public static Environment currentEnvironment() {
        return environment(epochNanos());
    }

    /**
     * Ends the current window now, writing its sampled methods to the recording, and starts
     * the next. The caller resets the counts ({@link Sampler#resetCounts()}) straight
     * after, or the next window counts this one's samples again. Returns the window
     * written.
     *
     * @throws IOException if the file couldn't grow to hold the window; the next window
     *     starts anyway
     */
    public synchronized Window capture() throws IOException {
        return capture(null);
    }

    void drain(MemorySession memory, boolean stop) throws IOException {
        memory.drain(writer, stop);
    }

    void finishMemory(MemorySession memory) throws IOException {
        memory.finish(writer);
    }

    synchronized Window capture(MemorySession memory) throws IOException {
        Map<Long, MemorySession.Hit> hits = memory == null ? Map.of() : memory.hits();
        capturing.clear();
        long end = epochNanos();
        Map<CodeKind, Long> kinds = Sampler.kindCounts();
        List<InstructionProfile> sampled = new ArrayList<>();
        Sampler.forEachMethod(profile -> {
            if (profile.total() > 0 || (!hits.isEmpty() && hits.containsKey(profile.address()))) {
                try {
                    sampled.add(profile.snapshot());
                } catch (ConcurrentModificationException unloaded) {
                    // Unloaded and its storage reused: its samples are lost with it.
                }
            }
        });
        List<MethodRecord> methods = new ArrayList<>(sampled.size());
        List<MethodRecord> memoryMethods = new ArrayList<>();
        for (InstructionProfile profile : sampled) {
            // A method sampled only by the PMU has no CPU counts.
            if (profile.total() > 0) {
                methods.add(record(profile, 0));
            }
            if (!hits.isEmpty()) {
                var hit = hits.get(profile.address());
                if (hit != null && hit.compileId() == profile.compileId()) {
                    memoryMethods.add(record(profile, hit.count()));
                }
            }
        }
        Window window = new Window(windowStart, end, kinds.get(CodeKind.COMPILED), kinds.get(CodeKind.INTERPRETED),
                kinds.get(CodeKind.STUB), kinds.get(CodeKind.NATIVE), kinds.get(CodeKind.UNKNOWN), methods);
        windowStart = end;
        try {
            writer.write(window);
            if (!memoryMethods.isEmpty()) {
                writer.writeMemoryMethods(memoryMethods);
            }
            captured.addAll(capturing);
        } finally {
            capturing.clear();
        }
        return window;
    }

    /**
     * Finishes the recording: the windows captured are kept, but the current one isn't
     * captured. Does nothing if already closed.
     */
    @Override
    public synchronized void close() throws IOException {
        writer.close();
    }

    private MethodRecord record(InstructionProfile profile, long memoryCount) {
        if (profile.pcShift() != environment.instructionSizeShift()) {
            throw new IllegalStateException("the sampler counts every " + profile.bytesPerCount()
                    + " bytes, but this architecture's instruction size shift is " + environment.instructionSizeShift());
        }
        CharBuffer counts = memoryCount > 0 ? CharBuffer.allocate(0) : profile.counts();
        int nonZero = 0;
        for (int i = 0; i < counts.limit(); i++) {
            if (counts.get(i) != 0) {
                nonZero++;
            }
        }
        int[] offsets = new int[nonZero];
        int[] values = new int[nonZero];
        int bytesPerCount = profile.bytesPerCount();
        for (int i = 0, j = 0; i < counts.limit(); i++) {
            if (counts.get(i) != 0) {
                offsets[j] = i * bytesPerCount;
                values[j++] = counts.get(i);
            }
        }
        int codeSize = profile.methodSize();
        byte[] code = null;
        Compilation compilation = new Compilation(profile.address(), profile.compileId());
        if (!captured.contains(compilation) && !capturing.contains(compilation)) {
            Optional<byte[]> copied = profile.machineCode();
            // The format holds code_size bytes; the code of an nmethod longer than 64 KiB is
            // cut there, like its counters.
            if (copied.isPresent() && copied.get().length >= codeSize) {
                code = Arrays.copyOf(copied.get(), codeSize);
                capturing.add(compilation);
            }
        }
        long count = memoryCount > 0 ? memoryCount : profile.total();
        return new MethodRecord(profile.profileLength(), profile.address(), count, profile.compileId(),
                profile.headerOffset(), codeSize, profile.compLevel(), string(0, profile.classSignatureCode(), profile),
                string(1, profile.methodNameCode(), profile), string(2, profile.methodSignatureCode(), profile),
                profile.hasMissingCounts(), offsets, values, code);
    }

    private String string(int dictionary, int code, InstructionProfile profile) {
        return strings.get(dictionary).computeIfAbsent(code, unused -> {
            String value = switch (dictionary) {
                case 0 -> profile.classSignature();
                case 1 -> profile.methodName();
                default -> profile.methodSignature();
            };
            // Unknown strings are empty; U+0000 can't be written.
            return value == null ? "" : value.replace('\0', '\uFFFD');
        });
    }

    private static long epochNanos() {
        Instant now = Instant.now();
        return now.getEpochSecond() * 1_000_000_000L + now.getNano();
    }

    // Where the recording is made, read now.
    static Environment environment(long createdNanos) {
        HotSpotDiagnosticMXBean diagnostics = ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class);
        Map<String, String> flags = new LinkedHashMap<>();
        for (String name : CODE_SHAPING_FLAGS) {
            option(diagnostics, name).ifPresent(option -> flags.put(name, option.getValue()));
        }
        // Then every other flag whose origin isn't the default: those set on the command line
        // and the writeable ones the bean lists. Ergonomically set flags it can't enumerate
        // are only recorded if listed above.
        List<String> named = new ArrayList<>();
        for (String argument : ManagementFactory.getRuntimeMXBean().getInputArguments()) {
            if (argument.startsWith("-XX:")) {
                String flag = argument.substring(4);
                int equals = flag.indexOf('=');
                if (equals >= 0) {
                    flag = flag.substring(0, equals);
                } else if (flag.startsWith("+") || flag.startsWith("-")) {
                    flag = flag.substring(1);
                }
                named.add(flag);
            }
        }
        for (VMOption option : diagnostics.getDiagnosticOptions()) {
            named.add(option.getName());
        }
        for (String name : named) {
            if (!flags.containsKey(name)) {
                option(diagnostics, name)
                        .filter(option -> option.getOrigin() != VMOption.Origin.DEFAULT)
                        .ifPresent(option -> flags.put(name, option.getValue()));
            }
        }
        String gc = "";
        for (String collector : COLLECTORS) {
            int colon = collector.indexOf(':');
            if (option(diagnostics, collector.substring(0, colon)).map(o -> "true".equals(o.getValue())).orElse(false)) {
                gc = collector.substring(colon + 1);
                break;
            }
        }
        long maxHeap = option(diagnostics, "MaxHeapSize").map(o -> parseLong(o.getValue())).orElse(-1L);
        if (maxHeap < 0) {
            maxHeap = Runtime.getRuntime().maxMemory();
        }
        List<Environment.VmFlag> flagList = new ArrayList<>();
        flags.forEach((name, value) -> flagList.add(new Environment.VmFlag(name, value)));
        String arch = System.getProperty("os.arch", "");
        CpuIdentity cpu = CpuIdentity.current();
        return new Environment(createdNanos, property("os.name"), property("os.version"), arch,
                clean(Sampler.libc()), Runtime.getRuntime().availableProcessors(), property("java.vm.name"),
                property("java.vm.vendor"), property("java.vm.version"), Runtime.version().feature(), gc, maxHeap,
                instructionSizeShift(arch), flagList, clean(cpu.id()), clean(cpu.name()));
    }

    /** The agent's PC_SHIFT on this architecture: 2 on AArch64, whose instructions are 4 bytes. */
    static int instructionSizeShift(String arch) {
        String normalised = arch.toLowerCase(Locale.ROOT);
        return normalised.equals("aarch64") || normalised.equals("arm64") ? 2 : 0;
    }

    private static Optional<VMOption> option(HotSpotDiagnosticMXBean diagnostics, String name) {
        try {
            return Optional.of(diagnostics.getVMOption(name));
        } catch (IllegalArgumentException notOnThisJvm) {
            return Optional.empty();
        }
    }

    private static long parseLong(String value) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String property(String name) {
        return clean(System.getProperty(name, ""));
    }

    private static String clean(String value) {
        return value == null ? "" : value.replace('\0', '\uFFFD');
    }

    private record Compilation(long address, int compileId) {}
}
