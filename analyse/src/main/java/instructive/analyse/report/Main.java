package instructive.analyse.report;

import instructive.analyse.ControlFlowGraph;
import instructive.analyse.IssueSchedule;
import instructive.analyse.Microarchitecture;
import instructive.disassemble.Instruction;
import instructive.recording.Environment;
import instructive.recording.MethodRecord;
import instructive.recording.Recording;
import instructive.recording.RecordingReader;
import instructive.recording.Window;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * The analysis half of the command-line tool, run on a recording wherever there is a
 * JVM and the {@code analyse}, {@code disassemble} and {@code recording} jars:
 *
 * <pre>
 * hotspots &lt;recording&gt; [--top N]
 *     the N (default 5) hottest compiled methods, and the rules each triggers
 * profile &lt;recording&gt; &lt;rank | name&gt; [--compile-id ID] [--all] [--range FROM-TO] [--bytes]
 *     one method's instructions with their samples
 * gantt &lt;recording&gt; &lt;rank | name&gt; [--compile-id ID] [--loop OFFSET | --method] [--all-findings] [-o FILE]
 *     an HTML Gantt chart of when the instructions of a method's hottest loop could issue
 * </pre>
 *
 * <p>Output is kept short, for an agent reading it: one line per finding, and a method's
 * instructions only when asked for.
 */
public final class Main {
    static final int DEFAULT_TOP = 5;
    // Findings covering less of a method's samples are summarised, not listed.
    static final int MINOR_PERCENT = 1;

    private static final String USAGE = """
            usage:
              mem <recording> [-t load|store|other|rmw] [-s code,site,mem,tlb,region,tid,cpu,...]
                  [--top N] [--where key=value] [--by weight|samples|mean|perf-weight] [--format json]
                  [-D for raw TSV]
              profile <recording> <rank|name> --mem [--compile-id ID] [--range FROM-TO]
                  Exact memory samples and disassembly.
              hotspots <recording> [--top N] [--all-findings]
                  The N (default 5) compiled methods with most samples, and the rules each triggers;
                  findings covering under 1% of a method's samples are only counted, unless --all-findings.
              profile <recording> <rank|name> [--compile-id ID] [--all] [--range FROM-TO] [--bytes]
                  One method's sampled instructions: by its rank in hotspots, or the hottest whose name
                  contains <name>. --all lists every instruction, --range only offsets FROM to TO (hex,
                  e.g. 0x80-0x120), --bytes adds the instruction bytes.
              gantt <recording> <rank|name> [--compile-id ID] [--loop OFFSET | --method] [--all-findings] [-o FILE]
                  An HTML Gantt chart of one iteration of the method's hottest innermost loop (or of the loop
                  whose header is at OFFSET, hex, or with --method the method from its entry): when each
                  instruction could issue, how long its latency is, its vector width and samples, with
                  branches forked into their arms, and the rules' findings shaded on the instructions they
                  implicate (minor ones too with --all-findings). Written to FILE, or standard output.""";

    private Main() {}

    public static void main(String[] args) {
        System.exit(run(args, System.out, System.err));
    }

    /** Runs a command; returns the exit status: 0, 1 if it failed, 2 for a usage error. */
    static int run(String[] args, PrintStream out, PrintStream err) {
        if (List.of(args).contains("-h") || List.of(args).contains("--help")) {
            out.println(USAGE);
            return 0;
        }
        if (args.length < 2) {
            err.println(USAGE);
            return 2;
        }
        try {
            switch (args[0]) {
                case "hotspots" -> hotspots(args, out);
                case "mem" -> MemoryReport.run(args, out);
                case "profile" -> {
                    if (List.of(args).contains("--mem")) MemoryReport.run(args, out);
                    else profile(args, out);
                }
                case "gantt" -> gantt(args, out);
                default -> throw new UsageException("unknown command: " + args[0]);
            }
            return 0;
        } catch (UsageException e) {
            err.println(e.getMessage());
            err.println(USAGE);
            return 2;
        } catch (IOException | IllegalArgumentException e) {
            err.println("error: " + e.getMessage());
            return 1;
        }
    }

    private static void hotspots(String[] args, PrintStream out) throws IOException {
        int top = DEFAULT_TOP;
        boolean allFindings = false;
        for (int i = 2; i < args.length; i++) {
            if (args[i].equals("--top") && i + 1 < args.length) {
                top = positive(args[++i], "--top");
            } else if (args[i].equals("--all-findings")) {
                allFindings = true;
            } else {
                throw new UsageException("unexpected argument: " + args[i]);
            }
        }
        Path file = Path.of(args[1]);
        Hotspots hotspots = Hotspots.of(RecordingReader.readCpu(file));
        describe(file, hotspots, out);
        List<MethodRecord> methods = hotspots.methods();
        if (methods.isEmpty()) {
            out.println();
            out.println("No compiled method was sampled.");
            return;
        }
        Analysis analysis = Analysis.of(hotspots.recording().environment());
        int shown = Math.min(top, methods.size());
        out.println();
        out.printf(Locale.ROOT, "Top %d of %d compiled methods by samples:%n", shown, methods.size());
        Set<String> triggered = new LinkedHashSet<>();
        for (int i = 0; i < shown; i++) {
            MethodRecord method = methods.get(i);
            out.println();
            out.printf(Locale.ROOT, "#%d %s%n", i + 1, method.name());
            out.printf(Locale.ROOT, "   %s, compile id %d: %d samples, %s of all, %s of compiled%s%n",
                    ProfileListing.tier(method.compLevel()), method.compileId(), method.count(),
                    percent(method.count(), hotspots.totalSamples()), percent(method.count(), hotspots.compiledSamples()),
                    method.missingCounts() ? " (some not attributed to instructions: the agent's counters were full)" : "");
            if (method.code() == null) {
                out.println("   machine code not captured: no rules applied");
                continue;
            }
            Analysis.MethodAnalysis analysed = analysis.analyse(method);
            analysed.ipc().ifPresent(ipc -> out.printf(Locale.ROOT, "   %s%n",
                    Analysis.describe(ipc, method.codeBegin())));
            List<Analysis.Finding> findings = analysed.findings();
            if (findings.isEmpty()) {
                out.println("   no rule triggered");
            }
            Map<String, Integer> minor = new TreeMap<>();
            for (Analysis.Finding finding : findings) {
                if (!allFindings && isMinor(finding, method)) {
                    minor.merge(finding.rule(), 1, Integer::sum);
                    continue;
                }
                out.printf(Locale.ROOT, "   %s: %s%n", finding.rule(), finding.summary());
                triggered.add(finding.rule());
            }
            if (!minor.isEmpty()) {
                StringBuilder counts = new StringBuilder();
                minor.forEach((rule, count) -> counts.append(counts.length() == 0 ? "" : ", ").append(count)
                        .append(' ').append(rule));
                out.printf(Locale.ROOT, "   (and %s, each covering under %d%% of the method's samples: "
                        + "--all-findings lists them)%n", counts, MINOR_PERCENT);
            }
        }
        if (!triggered.isEmpty()) {
            out.println();
            out.println("Rules:");
            for (String rule : triggered) {
                out.printf(Locale.ROOT, "  %s: %s.%n", rule, Analysis.RULES.get(rule));
            }
        }
        out.println();
        out.println("Offsets are from each method's first instruction. To see a method's instructions and samples: "
                + "instructive profile " + file + " <rank> [--range FROM-TO | --all]");
    }

    // A finding covering under MINOR_PERCENT of a sampled method's samples: listing every
    // one would bury the findings that matter (a large method can have dozens of
    // straight-line chains with a sample or two each).
    private static boolean isMinor(Analysis.Finding finding, MethodRecord method) {
        return method.count() > 0 && finding.samples() * 100 < (long) MINOR_PERCENT * method.count();
    }

    private static void describe(Path file, Hotspots hotspots, PrintStream out) {
        Recording recording = hotspots.recording();
        Environment environment = recording.environment();
        long nanos = 0;
        long compiled = 0, interpreted = 0, stub = 0, nativeCode = 0, unknown = 0;
        for (Window window : recording.windows()) {
            nanos += Math.max(0, window.endNanos() - window.startNanos());
            compiled += window.compiled();
            interpreted += window.interpreted();
            stub += window.stub();
            nativeCode += window.nativeCode();
            unknown += window.unknown();
        }
        long total = hotspots.totalSamples();
        out.printf(Locale.ROOT, "Recording %s%n", file);
        out.printf(Locale.ROOT, "  %s %s (Java %d), %s %s, %s GC, %d CPUs%n", environment.vmName(),
                environment.vmVersion(), environment.javaFeatureVersion(), environment.osName(), environment.osArch(),
                environment.gc().isEmpty() ? "unknown" : environment.gc(), environment.cpuCount());
        Microarchitecture.of(environment).ifPresent(core -> out.printf(Locale.ROOT, "  %s%s; instruction costs: %s%n",
                environment.cpuName().isEmpty() ? "CPU" : environment.cpuName(),
                environment.cpu().isEmpty() ? "" : " (" + environment.cpu() + ")", core.reason()));
        out.printf(Locale.ROOT, "  %.1f s in %d window(s); %d samples of CPU time: %d compiled (%s), %d interpreted, "
                        + "%d stub, %d native, %d unknown%n",
                nanos / 1e9, recording.windows().size(), total, compiled, percent(compiled, total), interpreted, stub,
                nativeCode, unknown);
        if (!hotspots.methods().isEmpty() && hotspots.methods().stream().allMatch(method -> method.code() == null)) {
            out.println("  No machine code was captured, so no rules can be applied: the agent couldn't read the "
                    + "JVM's code cache (on macOS, JDKs before 25 don't export the VMStructs it needs).");
        }
        if (total > 0 && compiled * 2 < total) {
            out.println("  Most samples aren't in compiled Java code: native code (JNI, the JVM, GC), the "
                    + "interpreter or stubs, which the rules don't cover.");
        }
    }

    private static void profile(String[] args, PrintStream out) throws IOException {
        if (args.length < 3) {
            throw new UsageException("profile needs a recording and a method");
        }
        String selector = args[2];
        Integer compileId = null;
        boolean everything = false;
        boolean bytes = false;
        int from = 0;
        int to = Integer.MAX_VALUE;
        for (int i = 3; i < args.length; i++) {
            switch (args[i]) {
                case "--all" -> everything = true;
                case "--bytes" -> bytes = true;
                case "--compile-id" -> {
                    if (i + 1 == args.length) {
                        throw new UsageException("--compile-id needs a value");
                    }
                    compileId = Integer.parseInt(args[++i]);
                }
                case "--range" -> {
                    if (i + 1 == args.length) {
                        throw new UsageException("--range needs FROM-TO");
                    }
                    String[] range = args[++i].split("-", 2);
                    if (range.length != 2) {
                        throw new UsageException("--range needs FROM-TO, e.g. 0x80-0x120: " + args[i]);
                    }
                    from = offset(range[0]);
                    to = offset(range[1]);
                    everything = true;
                }
                default -> throw new UsageException("unexpected argument: " + args[i]);
            }
        }
        Path file = Path.of(args[1]);
        Hotspots hotspots = Hotspots.of(RecordingReader.readCpu(file));
        MethodRecord method = select(hotspots, selector, compileId, out);
        Analysis analysis = Analysis.of(hotspots.recording().environment());
        out.printf(Locale.ROOT, "#%d ", hotspots.rankOf(method));
        List<String> notes = analysis.analyse(method).ipc()
                .map(ipc -> List.of(Analysis.describe(ipc, method.codeBegin()))).orElse(List.of());
        new ProfileListing(analysis.disassembler(), from, to, everything, bytes, analysis.microarchitecture())
                .format(method, out, notes);
    }

    private static void gantt(String[] args, PrintStream out) throws IOException {
        if (args.length < 3) {
            throw new UsageException("gantt needs a recording and a method");
        }
        String selector = args[2];
        Integer compileId = null;
        Integer loopOffset = null;
        boolean wholeMethod = false;
        boolean allFindings = false;
        Path output = null;
        for (int i = 3; i < args.length; i++) {
            switch (args[i]) {
                case "--method" -> wholeMethod = true;
                case "--all-findings" -> allFindings = true;
                case "--compile-id", "--loop", "-o" -> {
                    if (i + 1 == args.length) {
                        throw new UsageException(args[i] + " needs a value");
                    }
                    String value = args[++i];
                    switch (args[i - 1]) {
                        case "--compile-id" -> compileId = Integer.parseInt(value);
                        case "--loop" -> loopOffset = offset(value);
                        default -> output = Path.of(value);
                    }
                }
                default -> throw new UsageException("unexpected argument: " + args[i]);
            }
        }
        if (wholeMethod && loopOffset != null) {
            throw new UsageException("--loop and --method can't be combined");
        }
        Path file = Path.of(args[1]);
        Hotspots hotspots = Hotspots.of(RecordingReader.readCpu(file));
        MethodRecord method = select(hotspots, selector, compileId, output == null ? System.err : out);
        if (method.code() == null) {
            throw new IllegalArgumentException("the machine code of " + method.name() + " wasn't captured");
        }
        Analysis analysis = Analysis.of(hotspots.recording().environment());
        long base = method.codeBegin();
        List<Instruction> code = analysis.disassembler().decodeAll(method.code(), base);
        ControlFlowGraph controlFlow = ControlFlowGraph.of(code);
        long[] samples = code.stream().mapToLong(Analysis.everyByte(method, base)).toArray();
        int loop = -1;
        if (loopOffset != null) {
            for (int l = 0; l < controlFlow.loops().size(); l++) {
                int header = controlFlow.blocks().get(controlFlow.loops().get(l).header()).start();
                if (code.get(header).address() - base == loopOffset) {
                    loop = l;
                }
            }
            if (loop < 0) {
                throw new IllegalArgumentException(String.format(Locale.ROOT, "no loop starts at +0x%x in %s",
                        loopOffset, method.name()));
            }
        }
        Microarchitecture core = analysis.microarchitecture();
        Optional<Analysis.SveVectorLength> sve = analysis.sveVectorLength(controlFlow);
        int sveBytes = sve.map(Analysis.SveVectorLength::bytes).orElse(IssueSchedule.DEFAULT_SVE_VECTOR_BYTES);
        IssueSchedule schedule = loop >= 0
                ? IssueSchedule.ofLoop(controlFlow, loop, analysis.registers(), analysis.branches(), core.costs(), samples,
                        sveBytes)
                : wholeMethod ? IssueSchedule.ofMethod(controlFlow, analysis.registers(), analysis.branches(),
                        core.costs(), samples, sveBytes)
                : IssueSchedule.ofHottestRegion(controlFlow, analysis.registers(), analysis.branches(), core.costs(),
                        samples, sveBytes);
        loop = schedule.loop();
        String region = loop >= 0 ? "one iteration of the " + GanttChart.describeLoop(controlFlow, loop, base)
                : "the method from its entry" + (wholeMethod ? "" : " (no loop has samples)");
        String subtitle = String.format(Locale.ROOT, "%s, compile id %d, %d samples: %s",
                ProfileListing.tier(method.compLevel()), method.compileId(), method.count(), region);
        List<Analysis.Finding> findings = new ArrayList<>();
        int minor = 0;
        for (Analysis.Finding finding : analysis.apply(method)) {
            if (allFindings || !isMinor(finding, method)) {
                findings.add(finding);
            } else {
                minor++;
            }
        }
        String html = new GanttChart(schedule, core, sve.orElse(null), base, method.name(), subtitle)
                .withRoles(analysis.roles(controlFlow)).withFindings(findings, minor, MINOR_PERCENT).html();
        if (output == null) {
            out.print(html);
        } else {
            Files.writeString(output, html);
            out.printf(Locale.ROOT, "wrote %s: %s, %d rows%s%n", output, region, schedule.rows().size(),
                    schedule.inferredIpc().map(ipc -> "; " + Analysis.describe(ipc, base)).orElse(""));
        }
    }

    // The method a selector names: a rank, or the hottest whose name contains it.
    private static MethodRecord select(Hotspots hotspots, String selector, Integer compileId, PrintStream out) {
        List<MethodRecord> candidates = new ArrayList<>();
        if (selector.chars().allMatch(Character::isDigit)) {
            candidates.add(hotspots.rank(Integer.parseInt(selector)));
        } else {
            for (MethodRecord method : hotspots.methods()) {
                if (method.name().contains(selector)) {
                    candidates.add(method);
                }
            }
        }
        if (compileId != null) {
            int id = compileId;
            candidates.removeIf(method -> method.compileId() != id);
        }
        if (candidates.isEmpty()) {
            throw new IllegalArgumentException("no compiled method matches " + selector
                    + (compileId != null ? " with compile id " + compileId : ""));
        }
        if (candidates.size() > 1) {
            out.printf(Locale.ROOT, "%d compiled methods match; showing the hottest. The others:%n", candidates.size());
            for (MethodRecord other : candidates.subList(1, Math.min(candidates.size(), 11))) {
                out.printf(Locale.ROOT, "  #%d %s, compile id %d, %d samples%n", hotspots.rankOf(other), other.name(),
                        other.compileId(), other.count());
            }
            out.println();
        }
        return candidates.get(0);
    }

    private static int offset(String text) {
        String trimmed = text.trim();
        if (trimmed.startsWith("+")) {
            trimmed = trimmed.substring(1);
        }
        try {
            return trimmed.startsWith("0x") || trimmed.startsWith("0X")
                    ? Integer.parseInt(trimmed.substring(2), 16)
                    : Integer.parseInt(trimmed, 16);
        } catch (NumberFormatException e) {
            throw new UsageException("not a hex offset: " + text);
        }
    }

    private static int positive(String text, String option) {
        try {
            int value = Integer.parseInt(text);
            if (value > 0) {
                return value;
            }
        } catch (NumberFormatException e) {
            // Reported below.
        }
        throw new UsageException(option + " needs a positive number: " + text);
    }

    private static String percent(long part, long whole) {
        return String.format(Locale.ROOT, "%.1f%%", whole == 0 ? 0.0 : 100.0 * part / whole);
    }

    private static final class UsageException extends IllegalArgumentException {
        UsageException(String message) {
            super(message);
        }
    }
}
