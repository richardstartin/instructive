package instructive.analyse.report;

import instructive.analyse.PointerChasingRule;
import instructive.disassemble.Disassembler;
import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import instructive.disassemble.RegisterModel;
import instructive.recording.MemoryProfile;
import instructive.recording.MemoryProfile.Sample;
import instructive.recording.MethodRecord;
import instructive.recording.Recording;
import instructive.recording.RecordingReader;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static instructive.recording.MemoryProfile.*;

final class MemoryReport {
    private static final Set<String> KEYS = Set.of("op", "code", "site", "mem", "tlb", "snoop",
            "locked", "blocked", "region", "cpu", "tid", "precision", "addr", "dso");
    private record Key(long address, int id) {}
    private record Group(String op, List<String> fields) {}

    private static final class Stats {
        long count, weight, valid, exact, address, ram;
        boolean spe;
        void add(Sample s) {
            count++;
            if (s.latency() > 0) { weight += s.latency(); valid++; }
            if (s.has(EXACT)) exact++;
            if (s.has(ADDRESS)) address++;
            if (s.has(SPE)) {
                spe = true;
            } else if (MemorySource.level(s).endsWith("RAM")) {
                ram++;
            }
        }

        // An architectural SPE cache miss doesn't tell us whether RAM served it.
        String ram(boolean json) {
            if (spe) {
                return json ? "null" : "n/a";
            }
            return Long.toString(ram);
        }

        double score(String by) {
            return switch (by) {
                case "mean" -> valid == 0 ? 0 : (double) weight / valid;
                case "samples" -> count;
                case "perf-weight" -> weight + count - valid;
                default -> weight;
            };
        }
    }

    private final Map<Key, MethodRecord> methods = new HashMap<>();
    private final Map<Key, Map<Long, Instruction>> instructions = new HashMap<>();
    private final Map<Group, Stats> groups = new HashMap<>();
    private final Map<String, Stats> totals = new HashMap<>();
    private final Map<String, String> filters = new HashMap<>();
    private final Stats all = new Stats();
    private final PrintStream out;
    private final Recording recording;
    private final MemoryProfile memory;
    private final String arch;
    private final boolean profile;
    private final String selector;
    private final List<String> keys = new ArrayList<>();
    private String by = "weight";
    private String type;
    private int top = 5, compileId = -1;
    private long from, to = Long.MAX_VALUE;
    private boolean dump, json;
    private MethodRecord selected;
    private final Map<Key, Set<Long>> cycles = new HashMap<>();

    static void run(String[] args, PrintStream out) throws IOException {
        MemoryReport report = new MemoryReport(args, out);
        report.print();
    }

    private MemoryReport(String[] args, PrintStream out) throws IOException {
        this.out = out;
        recording = RecordingReader.read(Path.of(args[1]));
        memory = recording.memory();
        if (memory == null) throw new IllegalArgumentException("CPU-only recording. Record with --mem.");
        arch = recording.environment().osArch();
        profile = args[0].equals("profile");
        if (profile && args.length < 3) throw new IllegalArgumentException("provide a method or CPU rank");
        selector = profile ? args[2] : null;
        for (int i = profile ? 3 : 2; i < args.length; i++) {
            String opt = args[i];
            switch (opt) {
                case "--mem" -> {}
                case "-D", "--dump-raw-samples" -> dump = true;
                default -> {
                    if (++i == args.length) throw new IllegalArgumentException("missing value for " + opt);
                    String value = args[i];
                    switch (opt) {
                        case "--top" -> top = Integer.parseInt(value);
                        case "--compile-id" -> compileId = Integer.parseInt(value);
                        case "-t", "--type" -> type = value;
                        case "--by" -> by = value;
                        case "-s", "--sort" -> keys.addAll(List.of(value.split(",")));
                        case "--format" -> {
                            if (!value.equals("json")) throw new IllegalArgumentException("expected --format json");
                            json = true;
                        }
                        case "--where" -> {
                            int split = value.indexOf('=');
                            if (split <= 0) throw new IllegalArgumentException("expected --where key=value");
                            filters.put(value.substring(0, split), value.substring(split + 1));
                        }
                        case "--range" -> {
                            var ends = value.split("-");
                            if (ends.length != 2) throw new IllegalArgumentException("expected FROM-TO");
                            from = Long.decode(ends[0]);
                            to = Long.decode(ends[1]);
                        }
                        default -> throw new IllegalArgumentException("unknown memory option " + opt);
                    }
                }
            }
        }
        if (type == null) type = dump || by.equals("perf-weight") ? "all" : "load,store";
        if (!KEYS.containsAll(keys) || !KEYS.containsAll(filters.keySet()))
            throw new IllegalArgumentException("memory keys: " + KEYS);
        if (!List.of("load", "store", "other", "rmw", "all", "load,store").contains(type)
                || !List.of("mean", "samples", "weight", "perf-weight").contains(by)
                || top < 1 || from < 0 || from > to || (dump && json))
            throw new IllegalArgumentException("invalid memory options");
        if ((keys.contains("addr") || filters.containsKey("addr")) && !memory.event().contains("raw addresses"))
            throw new IllegalArgumentException("data addresses redacted. Record with --addresses raw.");
        if (profile && (!keys.isEmpty() || json || dump)) throw new IllegalArgumentException("use mem for grouped output");
        if (!profile && (from != 0 || to != Long.MAX_VALUE)) throw new IllegalArgumentException("--range requires profile");
        if (keys.isEmpty()) keys.addAll(List.of("code", "site"));
        keys.removeIf("op"::equals);
        for (MethodRecord method : memory.methods()) {
            methods.merge(new Key(method.codeBegin(), method.compileId()), method,
                    (old, next) -> old.code() != null ? old : next);
        }
        if (profile) select();
    }

    private void select() {
        if (selector.matches("[0-9]+")) {
            var ranked = Hotspots.of(recording).rank(Integer.parseInt(selector));
            selected = methods.get(new Key(ranked.codeBegin(), ranked.compileId()));
        } else {
            Map<Key, Long> counts = new HashMap<>();
            for (var m : memory.methods()) {
                if (m.name().contains(selector) && (compileId < 0 || m.compileId() == compileId))
                    counts.merge(new Key(m.codeBegin(), m.compileId()), m.count(), Long::sum);
            }
            counts.entrySet().stream().max(Map.Entry.comparingByValue())
                    .ifPresent(e -> selected = methods.get(e.getKey()));
        }
        if (selected == null || (compileId >= 0 && selected.compileId() != compileId))
            throw new IllegalArgumentException("no matching memory samples for " + selector);
        if (selected.code() == null) throw new IllegalArgumentException("machine code unavailable for " + selector);
    }

    private Set<Long> chase(MethodRecord method) {
        return cycles.computeIfAbsent(new Key(method.codeBegin(), method.compileId()), k -> {
            Set<Long> pcs = new HashSet<>();
            if (method.code() == null) return pcs;
            var listing = Disassembler.forArchitecture(arch).orElseThrow().decodeAll(method.code(), method.codeBegin());
            for (var loop : new PointerChasingRule().apply(listing, RegisterModel.forArchitecture(arch).orElseThrow()))
                for (var load : loop.loads()) pcs.add(load.address());
            return pcs;
        });
    }

    private Map<Long, Instruction> code(MethodRecord method) {
        return instructions.computeIfAbsent(new Key(method.codeBegin(), method.compileId()), k -> {
            Map<Long, Instruction> result = new HashMap<>();
            if (method.code() != null)
                for (var ins : Disassembler.forArchitecture(arch).orElseThrow()
                        .decodeAll(method.code(), method.codeBegin())) result.put(ins.address(), ins);
            return result;
        });
    }

    private String mapping(int id) {
        if (id < 0 || id >= memory.mappings().size()) return "?";
        String label = memory.mappings().get(id);
        int tab = label.indexOf('\t');
        return tab < 0 ? label : label.substring(0, tab);
    }

    private String field(String key, Sample s, MethodRecord m) {
        return switch (key) {
            case "op" -> MemorySource.operation(s);
            case "mem" -> MemorySource.level(s);
            case "tlb" -> MemorySource.tlb(s);
            case "snoop" -> MemorySource.snoop(s);
            case "locked" -> !s.has(SPE) && (s.source() & (2L << 24)) != 0 ? "locked" : "?";
            case "blocked" -> MemorySource.blocked(s);
            case "region" -> mapping(s.dataMap());
            case "dso" -> s.codeBegin() != 0 ? "[jit]" : mapping(s.codeMap());
            case "code" -> {
                if (m != null) yield m.name() + " #" + m.compileId();
                if (s.codeBegin() != 0) yield "[unresolved JIT #" + s.compileId() + "]";
                yield mapping(s.codeMap());
            }
            case "site" -> s.pc() == 0 && s.codeMap() == 0 ? "?" : "+0x" + Long.toHexString(s.pc() - s.codeBegin());
            case "addr" -> s.has(RAW) ? "0x" + Long.toHexString(s.address()) : "?";
            case "cpu" -> s.cpu() < 0 ? "?" : Integer.toString(s.cpu());
            case "tid" -> Integer.toString(s.tid());
            case "precision" -> s.has(EXACT) ? "exact" : "inexact";
            default -> throw new IllegalArgumentException(key);
        };
    }

    private void sample(Sample s) {
        all.add(s);
        String op = MemorySource.operation(s);
        if (!type.equals("all") && !type.equals(op) &&
                !(type.equals("load,store") && (s.has(LOAD) || s.has(STORE)))) return;
        if (compileId >= 0 && s.compileId() != compileId) return;
        var key = new Key(s.codeBegin(), s.compileId());
        var m = methods.get(key);
        long offset = s.pc() - s.codeBegin();
        if (profile && (m != selected || offset < from || offset > to || !s.has(EXACT)
                || !code(m).containsKey(s.pc()) || op.equals("other"))) return;
        for (var f : filters.entrySet())
            if (!field(f.getKey(), s, m).equals(f.getValue())) return;
        if (dump) {
            out.printf("%d\t%d\t%d\t%s\t%s\t%s\t%s\t%s\t%d\t0x%x\t0x%x\t%s\t%s%n", s.time(), s.tid(),
                    s.cpu(), op, field("code", s, m), field("site", s, m), field("addr", s, m),
                    field("region", s, m), s.latency(), s.source(), s.weight(), field("precision", s, m),
                    MemorySource.level(s));
            return;
        }
        List<String> values = new ArrayList<>();
        if (profile) {
            values.add(Long.toString(offset));
        } else {
            for (String column : keys) values.add(field(column, s, m));
        }
        totals.computeIfAbsent(op, ignored -> new Stats()).add(s);
        groups.computeIfAbsent(new Group(op, values), ignored -> new Stats()).add(s);
    }

    private static String quote(String text) {
        StringBuilder b = new StringBuilder("\"");
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '"' || c == '\\') b.append('\\');
            if (c < 32) b.append(String.format("\\u%04x", (int) c));
            else b.append(c);
        }
        return b.append('"').toString();
    }

    // The timer and PMU are independent. Compare the same compilation, across all windows.
    private void cpuContext() {
        var cpu = Hotspots.of(recording);
        for (var m : cpu.methods()) {
            if (m.compileId() != selected.compileId() || m.codeBegin() != selected.codeBegin()
                    || !m.name().equals(selected.name())) continue;
            out.printf("CPU timer, whole recording: %d of %d samples in this compilation%n",
                    m.count(), cpu.totalSamples());
            if (m.code() != null && !m.missingCounts()) {
                Analysis.of(recording.environment()).analyse(m).ipc().ifPresent(ipc ->
                        out.printf("CPU model: %s (%d timer samples in region)%n",
                                Analysis.describe(ipc, m.codeBegin()), ipc.samples()));
            }
            return;
        }
        out.println("No CPU timer samples in this compilation.");
    }

    private void printEvent() {
        out.println(memory.event());
        out.println(memory.statistics());
        if (memory.incomplete()) {
            out.println("Warning: memory sampling stopped early. CPU samples cover the whole recording.");
        } else if (memory.hasLoss()) {
            out.println("Warning: lost samples or partial thread coverage can bias the ranking.");
        }
        if (memory.statistics().contains("mapsFailed=1") || memory.statistics().contains("mapsTruncated=1")) {
            out.println("Warning: mapping labels may be missing or stale.");
        }
    }

    private void print() throws IOException {
        if (dump) out.println("time_ns\ttid\tcpu\top\tcode\toffset\taddr\tregion\tlatency\tsource\tweight\tprecision\tmem");
        memory.forEach(this::sample);
        if (dump) return;
        if (json) out.print("{\"event\":" + quote(memory.event()) + ",\"statistics\":" + quote(memory.statistics())
                + ",\"records\":" + all.count + ",\"groups\":[");
        else {
            printEvent();
            out.printf("%d retained, %d exact IPs, %d with data address, %d positive weights%n",
                    all.count, all.exact, all.address, all.valid);
            if (profile) {
                out.printf("%s #%d tier %d  (exact memory operations only)%n",
                        selected.name(), selected.compileId(), selected.compLevel());
                cpuContext();
            }
            if (groups.isEmpty()) out.println("No matching memory samples.");
        }
        boolean first = true;
        for (String op : List.of("load", "store", "rmw", "other")) {
            Stats total = totals.get(op);
            if (total == null) continue;
            String order = by.equals("weight") && total.valid == 0 ? "samples" : by;
            if (!json) {
                out.printf("%n%s   %d samples, %d weighted, %s RAM   %s%n", op, total.count, total.valid,
                        total.ram(false), profile ? "by offset" : "by " + order);
                out.println(" Samples   Exact   RAM  Weighted  Mean cyc   Share   " +
                        (profile ? "Offset   Instruction                       Context" : String.join("  ", keys)));
            }
            List<Group> rows = groups.keySet().stream().filter(g -> g.op.equals(op)).sorted(profile
                    ? Comparator.comparingLong(g -> Long.parseLong(g.fields.get(0)))
                    : Comparator.<Group>comparingDouble(g -> groups.get(g).score(order)).reversed()
                        .thenComparing(g -> g.fields.toString())).limit(profile ? Long.MAX_VALUE : top).toList();
            for (Group row : rows) {
                Stats v = groups.get(row);
                String shareBy = order.equals("mean") ? "samples" : order;
                double share = 100.0 * v.score(shareBy) / total.score(shareBy);
                if (json) {
                    if (!first) out.print(",");
                    first = false;
                    out.print("{\"op\":" + quote(op) + ",\"samples\":" + v.count + ",\"exact\":" + v.exact
                            + ",\"ram\":" + v.ram(true) + ",\"weighted\":" + v.valid + ",\"weight\":" + v.weight
                            + ",\"shareBy\":" + quote(shareBy) + ",\"sharePct\":" + share);
                    for (int i = 0; i < keys.size(); i++)
                        out.print("," + quote(keys.get(i)) + ":" + quote(row.fields.get(i)));
                    out.print("}");
                } else {
                    String mean = v.valid == 0 ? "-" : String.format(Locale.ROOT, "%.1f", v.score("mean"));
                    out.printf(Locale.ROOT, "%8d %7d %5s %9d %9s %6.2f%%   ",
                            v.count, v.exact, v.ram(false), v.valid, mean, share);
                    if (profile) {
                        long offset = Long.parseLong(row.fields.get(0));
                        long pc = selected.codeBegin() + offset;
                        var ins = code(selected).get(pc);
                        boolean conflict = op.equals("store") && ins.kind() == InstructionKind.LOAD
                                || op.equals("load") && ins.kind() == InstructionKind.STORE;
                        String context = conflict ? "PMU operation disagrees with decode"
                                : chase(selected).contains(pc) ? "PointerChasing" : "";
                        out.printf("+0x%-5x %-33s %s%n", offset, ins.text(), context);
                    } else out.println(String.join("  ", row.fields));
                }
            }
        }
        if (json) out.println("]}");
    }
}
