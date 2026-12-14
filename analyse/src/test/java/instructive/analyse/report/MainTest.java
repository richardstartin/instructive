package instructive.analyse.report;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import instructive.disassemble.Disassembler;
import instructive.disassemble.Instruction;
import instructive.recording.Environment;
import instructive.recording.MethodRecord;
import instructive.recording.MemoryProfile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import instructive.recording.Recording;
import instructive.recording.RecordingWriter;
import instructive.recording.Window;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.function.IntPredicate;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The command-line analysis on recordings made of the rules' recorded listings: a linked
 * list's pointer chase, a megamorphic call and a string's unrolled sum, as three methods
 * sampled over two windows, on each architecture.
 */
class MainTest {
    private static final long BASE = 0x7000_0000L;
    private static final int CHASE_SCALE = 1000;

    @TempDir
    Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"aarch64", "x86_64"})
    void ranksTheHottestMethodsAndReportsTheirFindings(String arch) throws IOException {
        Path file = record(arch);
        String output = run(0, "hotspots", file.toString());
        int chase = output.indexOf("#1 Chase.sum(Ljava/util/List;)I");
        int call = output.indexOf("#2 Shapes.sumAreas([LShape;)D");
        int string = output.indexOf("#3 StringSum.testString()I");
        assertTrue(chase >= 0 && call > chase && string > call, output);
        assertTrue(output.substring(chase, call).contains("PointerChasing: loop +0x"), output);
        assertTrue(output.substring(call, string).contains("MegamorphicCall: call +0x"), output);
        assertTrue(output.substring(string).contains("MissedReductionVectorisation: loop +0x"), output);
        assertTrue(output.contains("#4 NoCode.run()V"), output);
        assertTrue(output.contains("machine code not captured: no rules applied"), output);
        // Each triggered rule is explained once.
        assertTrue(output.substring(output.indexOf("Rules:\n")).contains("\n  PointerChasing: "), output);
        assertEquals(output.indexOf("  MegamorphicCall: a virtual"), output.lastIndexOf("  MegamorphicCall: a virtual"));
        // Both windows' samples of the chase, as one method.
        assertTrue(output.contains("2.0 s in 2 window(s)"), output);
        String chaseLine = output.substring(chase, output.indexOf('\n', output.indexOf('\n', chase) + 1));
        long expected = total(arch, "linked-list-sum.tsv");
        assertTrue(chaseLine.contains(": " + expected + " samples"), chaseLine + " expected " + expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"aarch64", "x86_64"})
    void showsOnlyAsManyMethodsAsAskedFor(String arch) throws IOException {
        String output = run(0, "hotspots", record(arch).toString(), "--top", "2");
        assertTrue(output.contains("Top 2 of 4 compiled methods"), output);
        assertTrue(output.contains("#2 ") && !output.contains("#3 "), output);
    }

    @ParameterizedTest
    @ValueSource(strings = {"aarch64", "x86_64"})
    void listsAMethodsSampledInstructions(String arch) throws IOException {
        Path file = record(arch);
        String byRank = run(0, "profile", file.toString(), "1");
        assertTrue(byRank.startsWith("#1 Chase.sum(Ljava/util/List;)I\n  tier 4 (C2), compile id 1"), byRank);
        List<String> rows = byRank.lines().filter(line -> line.startsWith("  +0x")).toList();
        assertFalse(rows.isEmpty(), byRank);
        assertTrue(rows.stream().allMatch(line -> line.endsWith("%")), "only sampled instructions: " + byRank);

        String byName = run(0, "profile", file.toString(), "Chase.sum");
        assertEquals(byRank, byName);

        String everything = run(0, "profile", file.toString(), "1", "--all");
        assertTrue(everything.lines().filter(line -> line.startsWith("  +0x")).count() > rows.size(), everything);
        assertFalse(everything.contains("  ...\n"), "nothing skipped: " + everything);

        String range = run(0, "profile", file.toString(), "1", "--range", "0x10-0x20", "--bytes");
        List<String> ranged = range.lines().filter(line -> line.startsWith("  +0x")).toList();
        assertFalse(ranged.isEmpty(), range);
        assertTrue(range.contains("  bytes"), range);
        for (String line : ranged) {
            int offset = Integer.parseInt(line.trim().split(" ")[0].substring(3), 16);
            assertTrue(offset >= 0x10 && offset < 0x20, line);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"aarch64", "x86_64"})
    void drawsAGanttChartOfTheHottestLoop(String arch) throws IOException {
        Path file = record(arch);
        Path chart = directory.resolve(arch + ".html");
        String written = run(0, "gantt", file.toString(), "Chase.sum", "-o", chart.toString());
        assertTrue(written.contains("one iteration of the loop at +0x"), written);
        String html = Files.readString(chart);
        assertTrue(html.startsWith("<!DOCTYPE html>") && html.contains("<svg") && html.endsWith("</html>\n"), html);
        assertTrue(html.contains("Chase.sum(Ljava/util/List;)I"), html);
        // The pointer chase, shaded on its instructions and listed with what the rule means.
        assertTrue(html.contains("<div class=\"finding\" data-k=\"0\"><span class=\"swatch\" style=\"background:"
                + "#4e79a7\"></span><div><span class=\"rule\">PointerChasing</span> loop +0x"), html);
        assertTrue(html.contains("each iteration loads the address the next one loads from"), html);
        assertTrue(html.contains("<rect class=\"mark f0\" ") && html.contains("<rect class=\"band f0\" "), html);
        // The loop's back-edge, and a bar per instruction with its tooltip.
        assertTrue(html.contains("stroke-dasharray=\"2 2\" stroke-opacity=\"0.35\" marker-end=\"url(#dependency)\""), html);
        assertTrue(html.contains("<g class=\"bar\"><title>+0x"), html);

        String method = run(0, "gantt", file.toString(), "1", "--method");
        assertTrue(method.contains("the method from its entry"), method);
        assertTrue(run(1, "gantt", file.toString(), "1", "--loop", "0x3").contains("no loop starts at +0x3"));
        assertTrue(run(1, "gantt", file.toString(), "4").contains("wasn't captured"));
        assertTrue(run(2, "gantt", file.toString(), "1", "--loop", "0x3", "--method").contains("can't be combined"));
    }

    // The chase is 20 instructions per iteration, which the model completes every 8 cycles
    // (neoverse-n1: two dependent 4-cycle loads) or 10 (skylake), iterations overlapped: not
    // under 2 a cycle, and nor are the other methods, so LowIpc isn't reported. The same line
    // is in hotspots, profile and the Gantt chart.
    @ParameterizedTest
    @ValueSource(strings = {"aarch64", "x86_64"})
    void infersEachMethodsIpcWithIterationsOverlapped(String arch) throws IOException {
        Path file = record(arch);
        String hotspots = run(0, "hotspots", file.toString());
        int chase = hotspots.indexOf("#1 Chase.sum");
        int call = hotspots.indexOf("#2 Shapes.sumAreas");
        String chaseSection = hotspots.substring(chase, call);
        String ipc = chaseSection.lines().filter(line -> line.startsWith("   inferred IPC ")).findFirst()
                .orElseThrow(() -> new AssertionError(hotspots)).trim();
        boolean aarch64 = arch.equals("aarch64");
        assertTrue(ipc.matches("inferred IPC " + (aarch64 ? "2\\.50: 20 instructions in 8" : "2\\.00: 20 instructions in 10")
                + " cycles per iteration of loop \\+0x[0-9a-f]+, iterations overlapped"), ipc);
        assertFalse(hotspots.contains("LowIpc"), hotspots);
        // Every method with code has one, none without.
        assertEquals(3, hotspots.lines().filter(line -> line.startsWith("   inferred IPC ")).count(), hotspots);

        String profile = run(0, "profile", file.toString(), "1");
        assertTrue(profile.lines().limit(4).anyMatch(line -> line.equals("  " + ipc)), profile);

        Path chart = directory.resolve(arch + "-ipc.html");
        String written = run(0, "gantt", file.toString(), "1", "-o", chart.toString());
        assertTrue(written.endsWith("; " + ipc + "\n"), written);
        String html = Files.readString(chart);
        assertTrue(html.contains("<b>" + ipc + "</b>, on LLVM's " + (aarch64 ? "neoverse-n1" : "skylake")
                + " scheduling model (" + (aarch64 ? "aarch64" : "x86_64") + ", dispatching "), html);
        // The recording names no CPU, so the costs are a default's: the page warns.
        assertTrue(html.contains("<p class=\"warning\">&#9888; These are the costs of "
                + (aarch64 ? "neoverse-n1, the default for aarch64 (assumed neoverse-n1: CPU not recorded)"
                        : "skylake, the default for x86_64 (assumed skylake: CPU not recorded)")), html);
        assertTrue(html.contains("<p class=\"model\">Model: instructions dispatch in order"), html);
    }

    @ParameterizedTest
    @ValueSource(strings = {"aarch64"})
    void reportsWhatItCantDo(String arch) throws IOException {
        Path file = record(arch);
        assertTrue(run(1, "profile", file.toString(), "NoSuchMethod").contains("no compiled method matches"));
        assertTrue(run(1, "profile", file.toString(), "9").contains("no method ranked 9"));
        assertTrue(run(2, "hotspots").contains("usage:"));
        assertTrue(run(2, "mem").contains("usage:"));
        assertTrue(run(0, "hotspots", "--help").contains("usage:"));
        assertTrue(run(0, "profile", file.toString(), "1", "-h").contains("usage:"));
        assertTrue(run(2, "hotspots", file.toString(), "--top", "0").contains("--top needs a positive number"));
        assertTrue(run(1, "hotspots", directory.resolve("missing.rec").toString()).startsWith("error: "));
        assertTrue(run(0, "profile", file.toString(), "4").contains("the machine code wasn't captured"));
    }

    // The costs are those of the CPU the recording names: an M2's divider, and Zen 3's
    // (the x86 listing ran under Rosetta, but its samples are on the square roots).
    @ParameterizedTest
    @ValueSource(strings = {"aarch64", "x86_64"})
    void reportsSlowInstructionsOnTheRecordedCore(String arch) throws IOException {
        boolean aarch64 = arch.equals("aarch64");
        Disassembler disassembler = Disassembler.forArchitecture(arch).orElseThrow();
        MethodRecord method = aarch64
                ? method(arch, disassembler, "slow-divide.tsv", "LSlow;", "divide", "([I[I)J", 1, BASE, 1, index -> true)
                : method(arch, disassembler, "slow-sqrt-sum.tsv", "LSlow;", "sqrtSum", "([D)D", 1, BASE, 1, index -> true);
        Environment environment = new Environment(1_000_000_000L, "Linux", "6.1", arch, "glibc 2.35", 8,
                "OpenJDK 64-Bit Server VM", "Vendor", "25+36", 25, "G1", 1L << 30, aarch64 ? 2 : 0, List.of(),
                aarch64 ? "" : "x86 AuthenticAMD 25 1 1", aarch64 ? "Apple M2" : "AMD EPYC 7763 64-Core Processor");
        Path file = directory.resolve(arch + "-slow.rec");
        RecordingWriter.write(new Recording(environment, List.of(new Window(1_000_000_000L, 2_000_000_000L,
                method.count(), 0, 0, 0, 0, List.of(method)))), file);

        String hotspots = run(0, "hotspots", file.toString());
        String cpu = aarch64 ? "apple-m2" : "znver3";
        assertTrue(hotspots.contains("instruction costs: identified as " + cpu), hotspots);
        String finding = hotspots.lines().filter(line -> line.contains("SlowInstruction: loop +0x")).findFirst()
                .orElseThrow(() -> new AssertionError(hotspots));
        assertTrue(finding.contains(aarch64 ? "4 sdiv (latency 10, 1 per 10 cycles)" : "8 sqrtsd (latency 21"), finding);
        assertTrue(finding.contains("throughput-bound: " + (aarch64 ? "CyUnitIntDiv is busy 40 cycles per iteration, "
                + "40 of them for slow instructions" : "Zn3FP")), finding);
        assertTrue(hotspots.contains("  SlowInstruction: instructions costing far more"), hotspots);
        // The divider (or square root unit) bounds the loop: few instructions a cycle.
        String lowIpc = hotspots.lines().filter(line -> line.contains("LowIpc: loop +0x")).findFirst()
                .orElseThrow(() -> new AssertionError(hotspots));
        assertTrue(lowIpc.contains("iterations overlapped"), lowIpc);
        if (aarch64) {
            assertTrue(lowIpc.contains("(84 samples): inferred IPC 0.60: 24 instructions in 40 cycles per iteration, "
                    + "iterations overlapped"), lowIpc);
        }
        assertTrue(hotspots.contains("  LowIpc: the method's hot code"), hotspots);

        String profile = run(0, "profile", file.toString(), "1");
        assertTrue(profile.contains("lat, rtput: latency and reciprocal throughput in cycles on " + cpu), profile);

        // An identified core: its model named, no warning.
        Path chart = directory.resolve(arch + "-slow.html");
        run(0, "gantt", file.toString(), "1", "-o", chart.toString());
        String html = Files.readString(chart);
        assertTrue(html.contains(aarch64 ? "on LLVM's apple-m1 scheduling model, which it uses for apple-m2 (aarch64, "
                : "on LLVM's znver3 scheduling model (x86_64, "), html);
        assertTrue(html.contains("micro-ops a cycle): identified as " + cpu), html);
        assertFalse(html.contains("class=\"warning\">"), html);
        String row = profile.lines().filter(line -> line.contains(aarch64 ? "sdiv" : "sqrtsd")).findFirst()
                .orElseThrow(() -> new AssertionError(profile));
        assertTrue(row.contains(aarch64 ? "  10  10.00" : "  21   9.00"), row);
    }

    // SVE code doesn't encode its vector length: the chart takes the recording's
    // MaxVectorSize, else infers it from the code (C2 compiled this daxpy for 256 bits,
    // under qemu), else assumes 128 bits and warns.
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "2|32|SVE vectors of 256 bits (4 64-bit elements high): MaxVectorSize=32 recorded.",
            "2|64|SVE vectors of 512 bits (8 64-bit elements high): MaxVectorSize=64 recorded; the offsets between "
                    + "unrolled SVE accesses suggest 256 bits.",
            "2||SVE vectors of 256 bits (4 64-bit elements high): inferred from the offsets between unrolled SVE "
                    + "accesses.",
            "|32|SVE vectors of 256 bits (4 64-bit elements high): inferred from the offsets between unrolled SVE "
                    + "accesses."})
    void chartsSveVectorsAtTheirLength(String useSve, String maxVectorSize, String expected) throws IOException {
        Disassembler disassembler = Disassembler.forArchitecture("aarch64").orElseThrow();
        MethodRecord method = method("aarch64", disassembler, "sve/daxpy-usesve2.tsv", "LRuleKernels;", "daxpy",
                "(D[D[D)V", 1, BASE, 1, index -> true);
        List<Environment.VmFlag> flags = new ArrayList<>();
        if (useSve != null) {
            flags.add(new Environment.VmFlag("UseSVE", useSve));
        }
        if (maxVectorSize != null) {
            flags.add(new Environment.VmFlag("MaxVectorSize", maxVectorSize));
        }
        Environment environment = new Environment(1_000_000_000L, "Linux", "6.1", "aarch64", "glibc 2.35", 8,
                "OpenJDK 64-Bit Server VM", "Vendor", "25+36", 25, "G1", 1L << 30, 2, flags);
        Path file = directory.resolve("sve-" + useSve + "-" + maxVectorSize + ".rec");
        RecordingWriter.write(new Recording(environment, List.of(new Window(1_000_000_000L, 2_000_000_000L,
                method.count(), 0, 0, 0, 0, List.of(method)))), file);
        Path chart = directory.resolve("sve-" + useSve + "-" + maxVectorSize + ".html");
        run(0, "gantt", file.toString(), "1", "-o", chart.toString());
        String html = Files.readString(chart);
        assertTrue(html.contains("<p class=\"model\">" + expected + "</p>"), html);
    }

    // With nothing to go on, 128 bits, with a warning.
    @Test
    void assumesSvesMinimumAndWarns() throws IOException {
        // One ld1w at [x12] per iteration with no step to scale: nothing to infer from.
        MethodRecord method = new MethodRecord(8, BASE, 1, 1, 0x80, 8, 4, "LK;", "k", "()V", false, new int[] {0},
                new int[] {1}, HexFormat.ofDelimiter(" ").parseHex("90 bd 40 a5 c0 03 5f d6"));
        Environment environment = new Environment(1_000_000_000L, "Linux", "6.1", "aarch64", "glibc 2.35", 8,
                "OpenJDK 64-Bit Server VM", "Vendor", "25+36", 25, "G1", 1L << 30, 2, List.of());
        Path file = directory.resolve("sve-unknown.rec");
        RecordingWriter.write(new Recording(environment, List.of(new Window(1_000_000_000L, 2_000_000_000L, 1, 0, 0,
                0, 0, List.of(method)))), file);
        Path chart = directory.resolve("sve-unknown.html");
        run(0, "gantt", file.toString(), "1", "-o", chart.toString());
        String html = Files.readString(chart);
        assertTrue(html.contains("<p class=\"warning\">&#9888; SVE vectors of 128 bits (2 64-bit elements high): "
                + "assumed: SVE's minimum"), html);
    }

    @ParameterizedTest
    @ValueSource(strings = {"aarch64", "x86_64"})
    void memoryOnlyMethodAndSourceDecoding(String arch) throws IOException {
        boolean arm = arch.equals("aarch64");
        var environment = new Environment(1, "Linux", "6.1", arch, "musl", 2, "HotSpot", "Vendor",
                "21", 21, "G1", 1L << 30, arm ? 2 : 0, List.of());
        // ldr w9, [x10, #0xc] or mov r10d, dword ptr [rsi + 0xc].
        byte[] code = HexFormat.of().parseHex(arm ? "490d40b9" : "448b560c");
        var method = new MethodRecord(4, BASE, 2, 17, 0, 4, 4, "LList;", "step", "()V",
                false, new int[0], new int[0], code);
        var b = ByteBuffer.allocate(2 * MemoryProfile.RECORD_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < 2; i++) {
            b.putLong(i + 1).putLong(BASE).putLong(0).putLong(arm ? 0x328L : 0x1a51081042L)
                    .putLong(i == 0 ? 412 : 0).putLong(BASE).putInt(23).putInt(0).putInt(17)
                    .putInt(MemoryProfile.LOAD | (arm ? MemoryProfile.SPE : 0) | (i == 0 ? MemoryProfile.EXACT : 0))
                    .putInt(0).putInt(0);
        }
        var memory = new MemoryProfile("test", List.of("?"), "lost=2", List.of(method),
                List.of(), List.of(b.array()));
        Path file = directory.resolve("memory.rec");
        RecordingWriter.write(new Recording(environment, List.of(), memory), file);
        String output = run(0, "mem", file.toString(), "-s", "mem,tlb", "--format", "json");
        assertTrue(output.contains("\"samples\":2,\"exact\":1"), output);
        assertTrue(output.contains(arm ? "LLC-miss" : "RAM"), output);
        assertTrue(output.contains(arm ? "\"ram\":null" : "\"ram\":2"), output);
        assertTrue(output.contains(arm ? "walk" : "L2-miss"), output);
        assertTrue(output.contains("\"weighted\":1,\"weight\":412"), output);
        String profile = run(0, "profile", file.toString(), "List.step", "--mem");
        assertTrue(profile.contains("No CPU timer samples"), profile);
        assertTrue(profile.contains(arm ? "n/a RAM" : "1 RAM"), profile);
        assertTrue(profile.contains("can bias the ranking"), profile);
        assertTrue(profile.contains(arm ? "ldr w9" : "mov r10d"), profile);
        assertTrue(profile.contains("1 samples, 1 weighted"), profile);
        assertTrue(run(0, "hotspots", file.toString()).contains("No compiled method"));
        assertTrue(run(1, "mem", file.toString(), "-s", "addr").contains("redacted"));
        var cpu = new MethodRecord(4, BASE, 5, 17, 0, 4, 4, "LList;", "step", "()V",
                false, new int[]{0}, new int[]{5}, code);
        var window = new instructive.recording.Window(0, 1, 5, 0, 0, 3, 0, List.of(cpu));
        Path combined = directory.resolve("combined.rec");
        RecordingWriter.write(new Recording(environment, List.of(window), memory), combined);
        assertTrue(run(0, "profile", combined.toString(), "1", "--mem")
                .contains("5 of 8 samples in this compilation"));
        assertTrue(run(1, "mem", record(arch).toString()).contains("CPU-only"));
    }
    // Runs the command, expecting `status`; returns what it printed.
    private static String run(int status, String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int actual = Main.run(args, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        String output = out.toString(StandardCharsets.UTF_8) + err.toString(StandardCharsets.UTF_8);
        assertEquals(status, actual, output);
        return output;
    }

    // Two windows: the chase's samples split between them, the others in one each.
    private Path record(String arch) throws IOException {
        Disassembler disassembler = Disassembler.forArchitecture(arch).orElseThrow();
        // Scaled, which changes no share a rule looks at, to rank them in this order.
        MethodRecord chase = method(arch, disassembler, "linked-list-sum.tsv", "LChase;", "sum", "(Ljava/util/List;)I",
                1, BASE, CHASE_SCALE, index -> true);
        MethodRecord firstHalf = method(arch, disassembler, "linked-list-sum.tsv", "LChase;", "sum",
                "(Ljava/util/List;)I", 1, BASE, CHASE_SCALE, index -> index % 2 == 0);
        MethodRecord secondHalf = method(arch, disassembler, "linked-list-sum.tsv", "LChase;", "sum",
                "(Ljava/util/List;)I", 1, BASE, CHASE_SCALE, index -> index % 2 != 0);
        MethodRecord call = method(arch, disassembler, "megamorphic-call-jdk25.tsv", "LShapes;", "sumAreas",
                "([LShape;)D", 2, BASE + 0x10000, 100, index -> true);
        MethodRecord string = method(arch, disassembler, "string-latin1.tsv", "LStringSum;", "testString", "()I", 3,
                BASE + 0x20000, 1, index -> true);
        assertTrue(chase.count() > call.count() && call.count() > string.count(), "listings in the expected order");
        MethodRecord noCode = new MethodRecord(64, BASE + 0x30000, 1, 4, 0x80, 64, 4, "LNoCode;", "run", "()V", false,
                new int[] {0}, new int[] {1}, null);
        int shift = arch.equals("aarch64") ? 2 : 0;
        Environment environment = new Environment(1_000_000_000L, "Linux", "6.1", arch, "glibc 2.35", 8,
                "OpenJDK 64-Bit Server VM", "Vendor", "25+36", 25, "G1", 1L << 30, shift, List.of());
        long all = chase.count() + call.count() + string.count() + 1;
        Window first = new Window(1_000_000_000L, 2_000_000_000L, all, 0, 0, 0, 0,
                nonEmpty(List.of(firstHalf, call, string, noCode)));
        Window second = new Window(2_000_000_000L, 3_000_000_000L, secondHalf.count(), 0, 0, 0, 0,
                nonEmpty(List.of(secondHalf)));
        Path file = directory.resolve(arch + ".rec");
        RecordingWriter.write(new Recording(environment, List.of(first, second)), file);
        return file;
    }

    private static List<MethodRecord> nonEmpty(List<MethodRecord> methods) {
        return methods.stream().filter(method -> method != null).toList();
    }

    private static long total(String arch, String listing) {
        long total = 0;
        for (String[] row : rows(arch, listing)) {
            total += Long.parseLong(row[1]);
        }
        return total * CHASE_SCALE;
    }

    // A listing as a recorded method, its counts multiplied by `scale`, keeping only those
    // at instructions `keep` accepts (by index); null if that leaves none.
    static MethodRecord method(String arch, Disassembler disassembler, String listing, String type,
            String name, String signature, int compileId, long address, int scale, IntPredicate keep) {
        List<String[]> rows = rows(arch, listing);
        StringBuilder hex = new StringBuilder();
        for (String[] row : rows) {
            hex.append(row[0]).append(' ');
        }
        byte[] code = HexFormat.ofDelimiter(" ").parseHex(hex.toString().trim());
        List<Instruction> instructions = disassembler.decodeAll(code, address);
        assertEquals(rows.size(), instructions.size(), listing);
        List<int[]> counted = new ArrayList<>();
        long total = 0;
        for (int i = 0; i < rows.size(); i++) {
            int count = Integer.parseInt(rows.get(i)[1]) * scale;
            if (count > 0 && keep.test(i)) {
                counted.add(new int[] {(int) (instructions.get(i).address() - address), count});
                total += count;
            }
        }
        if (total == 0) {
            return null;
        }
        return new MethodRecord(code.length, address, total, compileId, 0x80, code.length, 4, type, name, signature,
                false, counted.stream().mapToInt(pair -> pair[0]).toArray(),
                counted.stream().mapToInt(pair -> pair[1]).toArray(), code);
    }

    static List<String[]> rows(String arch, String listing) {
        String resource = "/instructive/analyse/" + (arch.equals("aarch64") ? "" : "x86/") + listing;
        try (InputStream in = MainTest.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalArgumentException("no resource " + resource);
            }
            List<String[]> rows = new ArrayList<>();
            for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                if (!line.isBlank() && !line.startsWith("#")) {
                    rows.add(line.split("\t"));
                }
            }
            return rows;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
