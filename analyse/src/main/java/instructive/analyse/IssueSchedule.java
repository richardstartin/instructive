package instructive.analyse;

import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import instructive.disassemble.Operand;
import instructive.disassemble.RegisterModel;
import instructive.disassemble.RegisterUsage;
import instructive.disassemble.aarch64.Aarch64Operands;
import instructive.disassemble.x86.X86Registers;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.IntPredicate;

/**
 * When each instruction of a region (one iteration of a loop, or the method from its
 * entry) could start, in whole cycles, on a simple model of a core: what a Gantt chart of
 * the region draws.
 *
 * <p>Each basic block of the region reachable from its entry along forward edges is
 * scheduled once, in a topological order of those edges (retreating edges are back-edges,
 * drawn as arrows to the block they return to), depth first, so the blocks of a branch's
 * arm follow one another. A block starts from the schedule at the end of its hottest
 * predecessor: the one whose way in has most samples, first of equals. So where a branch's
 * arms join, the code after them is drawn once, timed as if the hottest arm had been
 * taken; it doesn't depend on the other arms' producers. Every forward edge between two
 * scheduled blocks is a {@link Link}. An arm whose own blocks (reachable from it but from no
 * sibling) have no samples while a sibling's have some is {@linkplain Arm#greyed()
 * greyed}, its blocks too: the samples say it wasn't taken. The code after a join isn't
 * greyed unless only greyed arms reach it.
 *
 * <p>Instructions dispatch in order, as many a cycle as the core's dispatch width has
 * micro-ops for, and each starts at its dispatch or later: once the registers it reads
 * are ready (its writer's bar has ended) and its kind's throughput allows
 * (instructions of one mnemonic and cost start {@code 1 / rtput} a cycle: three in a cycle at 0.33,
 * one every three cycles at 3, so unrolled copies of an instruction are staggered by its
 * reciprocal throughput). So no bar overlaps the bar of an instruction it reads a register
 * from; a result is ready when its bar ends, so a latency of 0 counts as 1. An instruction
 * that loads and also reads registers other than its address (x86 folds loads into
 * arithmetic: {@code vpmulld zmm0, zmm0, zmmword ptr [...]}) is split: its load, which waits
 * only for the address registers, then its operation, which starts once the load is done and
 * every register it reads is ready, with the rest of its latency. The load can run alongside
 * the producers of the other operands; the operation can't. Registers are renamed, as on any out-of-order core, so only
 * true dependencies wait, and the window is unbounded. A load waits for the last store to its
 * {@linkplain MemoryLocations location} on its way in (store forwarding: ready when the store's
 * bar ends), only for locations matched exactly, so the chart and {@link #inferredIpc()} assume
 * indexed accesses ({@code hist[x]++}) never meet; {@link InferredIpc.Path#repeatedCycles()}
 * is the other extreme. Other memory dependencies aren't modelled, and flags only for a
 * conditional branch, which waits for the instruction that set the
 * flags it tests ({@link BranchModel}). The loop control that closes an iteration (the back-edge's branch
 * and what only it uses: the compare, the induction variable's update) starts once the rest
 * of the iteration has finished, though a core runs it early, so each iteration's chart ends
 * with its branch.
 * Values carried round a loop are taken as ready when the iteration starts. Costs are
 * LLVM's ({@link InstructionCosts}); an instruction without one counts as 1 cycle.
 */
public final class IssueSchedule {
    /**
     * The most taken paths the inferred IPC is a range over: with more, it is the hottest
     * path's alone.
     */
    public static final int MAXIMUM_PATHS = 16;

    /** The most rows a schedule has, whatever the paths. */
    public static final int MAXIMUM_ROWS = 4000;

    private static final double EPSILON = 1e-6;

    /**
     * One instruction on one path.
     *
     * @param instruction the instruction's index in the method
     * @param block       its basic block
     * @param start       the cycle its operation starts in (after its load, if it is split)
     * @param latency     the instruction's latency in the model, load included; 1 if it
     *                    isn't costed
     * @param cycles      the bar's width: its latency, less a split load's, at least 1; its
     *                    result is ready when the bar ends
     * @param loadStart   the cycle a split instruction's load starts in, or -1 if it isn't
     *                    split
     * @param loadCycles  the split load's latency, 0 if it isn't split
     * @param lanes       the 64-bit elements its widest register holds: 1 for scalars, 2 for
     *                    128-bit vectors (xmm, {@code v.4s}), 4 for ymm, 8 for zmm; an SVE
     *                    vector's from the schedule's vector length
     * @param samples     the instruction's samples
     * @param cost        its cost, if the model has one
     * @param greyed      whether it is in an arm the samples say wasn't taken
     * @param exits       blocks outside the region it may branch to
     * @param previous    the row before it on the way in: within its block the row above, for
     *                    a block's first row its hottest predecessor's last; -1 for the first
     * @param dependencies the rows on its way in (through hottest predecessors) that wrote the registers it reads (for a split
     *                     instruction, its operation's) and, for a conditional branch on the
     *                     flags, the row that set them; each once, in no particular order;
     *                     values carried round the loop or from before the region have none
     * @param addressDependencies for a split instruction, the rows that wrote its load's
     *                     address registers; empty otherwise
     */
    public record Row(int instruction, int block, int start, int latency, int cycles, int loadStart, int loadCycles,
            int lanes, long samples, Optional<InstructionCosts.Cost> cost, boolean greyed, int[] exits,
            int previous, int[] dependencies, int[] addressDependencies) {
        /** Whether {@code row} is one of its {@link #dependencies}. */
        public boolean dependsOn(int row) {
            return contains(dependencies, row);
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Row r && instruction == r.instruction && block == r.block && start == r.start
                    && latency == r.latency && cycles == r.cycles && loadStart == r.loadStart
                    && loadCycles == r.loadCycles && lanes == r.lanes && samples == r.samples && cost.equals(r.cost)
                    && greyed == r.greyed && Arrays.equals(exits, r.exits) && previous == r.previous
                    && Arrays.equals(dependencies, r.dependencies)
                    && Arrays.equals(addressDependencies, r.addressDependencies);
        }

        @Override
        public int hashCode() {
            return Objects.hash(instruction, block, start, latency, cycles, loadStart, loadCycles, lanes, samples,
                    cost, greyed, Arrays.hashCode(exits), previous, Arrays.hashCode(dependencies),
                    Arrays.hashCode(addressDependencies));
        }

        @Override
        public String toString() {
            return "Row[instruction=" + instruction + ", block=" + block + ", start=" + start + ", latency=" + latency
                    + ", cycles=" + cycles + ", loadStart=" + loadStart + ", loadCycles=" + loadCycles + ", lanes="
                    + lanes + ", samples=" + samples + ", cost=" + cost + ", greyed=" + greyed + ", exits="
                    + Arrays.toString(exits) + ", previous=" + previous + ", dependencies="
                    + Arrays.toString(dependencies) + ", addressDependencies=" + Arrays.toString(addressDependencies)
                    + "]";
        }

        /** This row started {@code cycles} later, its load too. */
        Row shifted(int cycles) {
            return new Row(instruction, block, start + cycles, latency, this.cycles, loadStart < 0 ? -1 : loadStart + cycles,
                    loadCycles, lanes, samples, cost, greyed, exits, previous, dependencies, addressDependencies);
        }

        /** The cycle its result is ready in: its bar's end. */
        public int end() {
            return start + cycles;
        }
    }

    /**
     * A run of rows of one basic block on one path: outlined in the chart.
     *
     * @param firstRow the first row, inclusive
     * @param lastRow  the last row, inclusive
     */
    public record BlockSpan(int block, int firstRow, int lastRow) {}

    /**
     * One arm of a branch: its own blocks, reachable from its first block but from no
     * sibling's, which the rows {@code firstRow..lastRow} hold (with any blocks a
     * depth-first order puts between them).
     *
     * @param branch   the index of the branch instruction
     * @param target   the block the arm starts at
     * @param blocks   its own blocks that were scheduled
     * @param firstRow the first row of its blocks, inclusive
     * @param lastRow  the last row of its blocks, inclusive
     * @param samples  the samples on the arm's own instructions, not on code shared with its
     *                 siblings
     * @param greyed   whether it has none while a sibling has some, or is inside an arm
     *                 that is greyed
     * @param depth    how many arms contain it
     */
    public record Arm(int branch, int target, int[] blocks, int firstRow, int lastRow, long samples,
            boolean greyed, int depth) {
        /** Whether {@code block} is one of its {@link #blocks}. */
        public boolean contains(int block) {
            return IssueSchedule.contains(blocks, block);
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Arm a && branch == a.branch && target == a.target && Arrays.equals(blocks, a.blocks)
                    && firstRow == a.firstRow && lastRow == a.lastRow && samples == a.samples && greyed == a.greyed
                    && depth == a.depth;
        }

        @Override
        public int hashCode() {
            return Objects.hash(branch, target, Arrays.hashCode(blocks), firstRow, lastRow, samples, greyed, depth);
        }

        @Override
        public String toString() {
            return "Arm[branch=" + branch + ", target=" + target + ", blocks=" + Arrays.toString(blocks)
                    + ", firstRow=" + firstRow + ", lastRow=" + lastRow + ", samples=" + samples + ", greyed="
                    + greyed + ", depth=" + depth + "]";
        }
    }

    private static final int[] NONE = {};

    /**
     * Control flow from one scheduled block to another along a forward edge: drawn as a
     * bold arrow.
     *
     * @param fromRow the last row of the block it leaves
     * @param toRow   the first row of the block it enters
     */
    public record Link(int fromRow, int toRow) {}

    /**
     * A branch back to an earlier row of the same path: a loop's back-edge.
     *
     * @param fromRow the branch's row
     * @param toRow   the first row of the block it returns to
     */
    public record BackEdge(int fromRow, int toRow) {}

    private final ControlFlowGraph controlFlow;
    private final CachingRegisterModel registers;
    private final BranchModel branches;
    private final InstructionCosts costs;
    private final long[] samples;
    private final BitSet region;
    private final int entry;
    private final int loop;
    private final List<Row> rows = new ArrayList<>();
    private final List<BlockSpan> spans = new ArrayList<>();
    private final List<Arm> arms = new ArrayList<>();
    private final List<BackEdge> backEdges = new ArrayList<>();
    private final List<Link> links = new ArrayList<>();
    // Per block, its first and last rows, or -1 if it wasn't scheduled.
    private final int[] firstRows;
    private final int[] lastRows;
    private boolean[] greyedBlocks = new boolean[0];
    // Per block, computed on first use: forward successors in the region, forward reach,
    // and for a fork its arms' own blocks.
    // They depend only on the graph and the region, so scratch schedules share them.
    private final int[][] forwardSuccessors;
    private final BitSet[] forwardReach;
    private final List<BitSet>[] ownBlocks;
    private final long[] blockSamples;
    // The blocks with samples (sample counts are never negative).
    private final BitSet sampledBlocks;
    private final Optional<InstructionCosts.Cost>[] cost;
    // What scheduling needs of each instruction, decoded from its text on first use and
    // shared with the scratch schedules steadyCycles reschedules paths in, many times over.
    private final Decoded[] decoded;
    // Dense ids of the registers and locations states track, and of throughput kinds:
    // states keep arrays indexed by them. Shared with scratch schedules, like decoded.
    private final Names names;
    private final Map<Kind, Integer> kinds;
    // Reused by schedule(): a row's dependencies before they become its lists.
    private int[] dependencyScratch = new int[8];
    private int[] addressScratch = new int[8];
    private final long[] paths;
    private final int sveVectorBytes;
    // The memory locations loads wait for stores to, and whether indexed ones are included.
    private final MemoryLocations memory;
    private final boolean indexed;
    private boolean truncated;

    @SuppressWarnings("unchecked")
    private IssueSchedule(ControlFlowGraph controlFlow, RegisterModel registers, BranchModel branches,
            InstructionCosts costs, long[] samples, BitSet region, int entry, int loop, int sveVectorBytes,
            MemoryLocations memory, boolean indexed) {
        this.controlFlow = controlFlow;
        this.memory = memory;
        this.indexed = indexed;
        this.sveVectorBytes = sveVectorBytes;
        this.loop = loop;
        this.registers = CachingRegisterModel.forCode(registers, controlFlow);
        this.branches = branches;
        this.costs = costs;
        this.samples = samples;
        this.region = region;
        this.entry = entry;
        List<Instruction> code = controlFlow.instructions();
        // Shared with the rules asking for the same code's costs (the slow instruction rule).
        cost = costs.of(code);
        decoded = new Decoded[code.size()];
        names = new Names(code.size());
        kinds = new HashMap<>();
        int blocks = controlFlow.blocks().size();
        forwardSuccessors = new int[blocks][];
        forwardReach = new BitSet[blocks];
        ownBlocks = new List[blocks];
        firstRows = new int[blocks];
        lastRows = new int[blocks];
        Arrays.fill(firstRows, -1);
        Arrays.fill(lastRows, -1);
        blockSamples = blockSamples(controlFlow, samples);
        sampledBlocks = new BitSet(blockSamples.length);
        for (int b = 0; b < blockSamples.length; b++) {
            if (blockSamples[b] != 0) {
                sampledBlocks.set(b);
            }
        }
        paths = countPaths();
    }

    // A schedule of the same code to reschedule rows in, sharing what was computed per
    // instruction: costs, decoded operands and path counts.
    private IssueSchedule(IssueSchedule original, boolean indexed) {
        this.controlFlow = original.controlFlow;
        this.memory = original.memory;
        this.indexed = indexed;
        this.sveVectorBytes = original.sveVectorBytes;
        this.loop = original.loop;
        this.registers = original.registers;
        this.branches = original.branches;
        this.costs = original.costs;
        this.samples = original.samples;
        this.region = original.region;
        this.entry = original.entry;
        this.cost = original.cost;
        this.decoded = original.decoded;
        this.names = original.names;
        this.kinds = original.kinds;
        this.forwardSuccessors = original.forwardSuccessors;
        this.forwardReach = original.forwardReach;
        this.ownBlocks = original.ownBlocks;
        this.firstRows = new int[original.firstRows.length];
        this.lastRows = new int[original.lastRows.length];
        Arrays.fill(firstRows, -1);
        Arrays.fill(lastRows, -1);
        this.blockSamples = original.blockSamples;
        this.sampledBlocks = original.sampledBlocks;
        this.paths = original.paths;
    }

    /**
     * An instruction's registers as scheduling uses them: its usage; the load's inputs (its
     * address registers and any predicate or mask it reads), empty unless it may load; whether
     * it is split into a load and an operation; its lanes; its throughput kind.
     */
    // A throughput kind: forms of one mnemonic can cost differently (add with a shift).
    private record Kind(String mnemonic, double reciprocalThroughput) {}

    private record Decoded(RegisterUsage usage, boolean split, int lanes,
            int kindId, int[] reads, boolean[] readIsLoadInput, int[] loadInputIds, int[] writes) {
    }

    private static final int[] NO_IDS = {};
    // Shared, all false, by length: most instructions don't load, so no read is a load input.
    private static final boolean[][] NO_LOAD_INPUTS = new boolean[16][];

    static {
        for (int i = 0; i < NO_LOAD_INPUTS.length; i++) {
            NO_LOAD_INPUTS[i] = new boolean[i];
        }
    }

    // Dense ids of the names a schedule's states track, in the order first met: registers by
    // their numbers (an array, not a map), memory locations by name, and each instruction's
    // locations, for loads and for stores, with indexed locations matched or not.
    private static final class Names {
        private int[] byNumber = new int[64];
        private final Map<String, Integer> locations = new HashMap<>();
        // The ids of the locations that are frame slots outside loops
        // (MemoryLocations.outsideSlot), which a change of frame invalidates.
        final BitSet outsideSlots = new BitSet();
        private int size;
        private final int[][][] loaded = new int[2][][];
        private final int[][][] stored = new int[2][][];

        Names(int instructions) {
            for (int k = 0; k < 2; k++) {
                loaded[k] = new int[instructions][];
                stored[k] = new int[instructions][];
            }
        }

        int register(int number) {
            if (number >= byNumber.length) {
                byNumber = Arrays.copyOf(byNumber, Math.max(number + 1, byNumber.length * 2));
            }
            int id = byNumber[number] - 1;
            if (id < 0) {
                id = size++;
                byNumber[number] = id + 1;
            }
            return id;
        }

        int[] registers(int[] numbers) {
            if (numbers.length == 0) {
                return NO_IDS;
            }
            int[] ids = new int[numbers.length];
            for (int k = 0; k < numbers.length; k++) {
                ids[k] = register(numbers[k]);
            }
            return ids;
        }

        int location(String name) {
            Integer id = locations.get(name);
            if (id == null) {
                id = size++;
                locations.put(name, id);
                if (MemoryLocations.outsideSlot(name)) {
                    outsideSlots.set(id);
                }
            }
            return id;
        }

        int[] locations(int[][][] cache, int index, boolean indexed, String[] names) {
            int[][] byIndex = cache[indexed ? 1 : 0];
            int[] ids = byIndex[index];
            if (ids == null) {
                ids = names.length == 0 ? NO_IDS : new int[names.length];
                for (int k = 0; k < names.length; k++) {
                    ids[k] = location(names[k]);
                }
                byIndex[index] = ids;
            }
            return ids;
        }
    }

    // The ids of the locations instruction `index` loads and stores.
    private int[] loadedLocations(int index) {
        return names.locations(names.loaded, index, indexed, memory.loads(index, indexed));
    }

    private int[] storedLocations(int index) {
        return names.locations(names.stored, index, indexed, memory.stores(index, indexed));
    }

    private Decoded decoded(int index) {
        Decoded d = decoded[index];
        if (d == null) {
            Instruction instruction = controlFlow.instructions().get(index);
            InstructionCosts.Cost c = cost[index].orElse(null);
            int latency = c == null ? 1 : c.latency();
            double reciprocal = c == null ? 1.0 : c.reciprocalThroughput();
            RegisterUsage usage = registers.usage(index);
            RegisterNumbers.Numbered numbered = registers.numbered(index);
            Set<String> reads = usage.reads();
            int[] readIds = names.registers(numbered.reads());
            int[] loadInputIds = NO_IDS;
            boolean[] readIsLoadInput = reads.size() < NO_LOAD_INPUTS.length ? NO_LOAD_INPUTS[reads.size()]
                    : new boolean[reads.size()];
            boolean split = false;
            if (usage.known() && c != null && c.mayLoad()) {
                // The load's inputs: its address registers and any predicate or mask (SVE's
                // p, AVX-512's k), which selects the lanes it loads, in that order, each once.
                // A predicated ld1d is one load, not a load and an operation.
                Set<String> addresses = registers.addresses(index);
                if (!addresses.isEmpty()) {
                    int[] inputs = new int[addresses.size() + reads.size()];
                    int n = 0;
                    for (String address : addresses) {
                        n = addOnce(inputs, n, names.register(registers.numbers().number(address)));
                    }
                    int k = 0;
                    for (String read : reads) {
                        if (isPredicate(read)) {
                            n = addOnce(inputs, n, readIds[k]);
                        }
                        k++;
                    }
                    loadInputIds = Arrays.copyOf(inputs, n);
                    readIsLoadInput = new boolean[reads.size()];
                    boolean other = false;
                    for (int r = 0; r < readIds.length; r++) {
                        readIsLoadInput[r] = contains(loadInputIds, readIds[r]);
                        other |= !readIsLoadInput[r];
                    }
                    split = latency > 1 && other;
                }
            }
            // Forms of one mnemonic can cost differently (add with a shift): a kind is both.
            Kind kind = new Kind(instruction.mnemonic(), reciprocal);
            Integer kindId = kinds.get(kind);
            if (kindId == null) {
                kindId = kinds.size();
                kinds.put(kind, kindId);
            }
            d = new Decoded(usage, split, lanes(registers.laneClass(index), sveVectorBytes), kindId, readIds,
                    readIsLoadInput, loadInputIds, names.registers(numbered.writes()));
            decoded[index] = d;
        }
        return d;
    }

    private static int addOnce(int[] ids, int count, int id) {
        if (contains(ids, count, id)) {
            return count;
        }
        ids[count] = id;
        return count + 1;
    }

    private static boolean contains(int[] ids, int id) {
        return contains(ids, ids.length, id);
    }

    private static boolean contains(int[] ids, int count, int id) {
        for (int i = 0; i < count; i++) {
            if (ids[i] == id) {
                return true;
            }
        }
        return false;
    }

    /**
     * SVE's vector length when none is given, in bytes: its minimum, 128 bits, which is also
     * every Neoverse N2's and V2's.
     */
    public static final int DEFAULT_SVE_VECTOR_BYTES = 16;

    /** One iteration of loop {@code loop} (an index in {@link ControlFlowGraph#loops()}). */
    public static IssueSchedule ofLoop(ControlFlowGraph controlFlow, int loop, RegisterModel registers,
            BranchModel branches, InstructionCosts costs, long[] samples) {
        return ofLoop(controlFlow, loop, registers, branches, costs, samples, DEFAULT_SVE_VECTOR_BYTES);
    }

    /**
     * One iteration of loop {@code loop}, SVE vectors {@code sveVectorBytes} long (which the
     * code doesn't encode: see {@code SveVectorLength}).
     */
    public static IssueSchedule ofLoop(ControlFlowGraph controlFlow, int loop, RegisterModel registers,
            BranchModel branches, InstructionCosts costs, long[] samples, int sveVectorBytes) {
        ControlFlowGraph.Loop l = controlFlow.loops().get(loop);
        return build(controlFlow, registers, branches, costs, samples, l.blocks(), l.header(), loop, sveVectorBytes);
    }

    /** The method from its entry: loops are walked once, their back-edges drawn as arrows. */
    public static IssueSchedule ofMethod(ControlFlowGraph controlFlow, RegisterModel registers, BranchModel branches,
            InstructionCosts costs, long[] samples) {
        return ofMethod(controlFlow, registers, branches, costs, samples, DEFAULT_SVE_VECTOR_BYTES);
    }

    /** The method from its entry, SVE vectors {@code sveVectorBytes} long. */
    public static IssueSchedule ofMethod(ControlFlowGraph controlFlow, RegisterModel registers, BranchModel branches,
            InstructionCosts costs, long[] samples, int sveVectorBytes) {
        BitSet all = new BitSet();
        all.set(0, controlFlow.blocks().size());
        return build(controlFlow, registers, branches, costs, samples, all, controlFlow.entry(), -1, sveVectorBytes);
    }

    /**
     * What {@code gantt} draws by default: one iteration of the {@linkplain #hottestLoop
     * hottest innermost loop}, or the method from its entry if no loop has samples.
     */
    public static IssueSchedule ofHottestRegion(ControlFlowGraph controlFlow, RegisterModel registers,
            BranchModel branches, InstructionCosts costs, long[] samples) {
        return ofHottestRegion(controlFlow, registers, branches, costs, samples, DEFAULT_SVE_VECTOR_BYTES);
    }

    /** The hottest region, SVE vectors {@code sveVectorBytes} long. */
    public static IssueSchedule ofHottestRegion(ControlFlowGraph controlFlow, RegisterModel registers,
            BranchModel branches, InstructionCosts costs, long[] samples, int sveVectorBytes) {
        return ofHottestRegion(controlFlow, registers, branches, costs, samples, sveVectorBytes,
                MemoryLocations.of(controlFlow, registers));
    }

    /** The hottest region of graphs shared with the rules, SVE vectors 128 bits long. */
    public static IssueSchedule ofHottestRegion(MethodGraphs graphs, BranchModel branches, InstructionCosts costs,
            long[] samples) {
        return ofHottestRegion(graphs.controlFlow(), graphs.registers(), branches, costs, samples,
                DEFAULT_SVE_VECTOR_BYTES, graphs.memoryLocations());
    }

    private static IssueSchedule ofHottestRegion(ControlFlowGraph controlFlow, RegisterModel registers,
            BranchModel branches, InstructionCosts costs, long[] samples, int sveVectorBytes, MemoryLocations memory) {
        int loop = hottestLoop(controlFlow, samples);
        BitSet region;
        int entry;
        if (loop >= 0) {
            ControlFlowGraph.Loop l = controlFlow.loops().get(loop);
            region = l.blocks();
            entry = l.header();
        } else {
            region = new BitSet();
            region.set(0, controlFlow.blocks().size());
            entry = controlFlow.entry();
        }
        return build(controlFlow, registers, branches, costs, samples, region, entry, loop, sveVectorBytes, memory);
    }

    /**
     * The share of a loop's samples under which a loop nested in it counts as cold: the
     * outer loop is then treated as innermost ({@link #hottestLoop}).
     */
    static final double COLD_NESTED_SHARE = 0.1;

    /**
     * The index of the innermost loop with most samples, or -1 if no loop has any. A loop
     * whose nested loops are cold (each under {@link #COLD_NESTED_SHARE} of its samples)
     * counts as innermost: a hot loop may hold a rarely run one, as a Snappy decoder's loop
     * holds a copy loop it seldom takes.
     */
    public static int hottestLoop(ControlFlowGraph controlFlow, long[] samples) {
        return hottestLoop(controlFlow, samples, loop -> true);
    }

    /** {@link #hottestLoop}, among the loops {@code considered} and nested in them. */
    static int hottestLoop(ControlFlowGraph controlFlow, long[] samples, IntPredicate considered) {
        List<ControlFlowGraph.Loop> loops = controlFlow.loops();
        long[] totals = new long[loops.size()];
        for (int loop = 0; loop < loops.size(); loop++) {
            BitSet blocks = loops.get(loop).blocks();
            for (int b = blocks.nextSetBit(0); b >= 0; b = blocks.nextSetBit(b + 1)) {
                ControlFlowGraph.BasicBlock block = controlFlow.blocks().get(b);
                for (int i = block.start(); i < block.end(); i++) {
                    totals[loop] += samples[i];
                }
            }
        }
        int best = -1;
        for (int loop = 0; loop < loops.size(); loop++) {
            if (!considered.test(loop) || totals[loop] == 0 || best >= 0 && totals[loop] <= totals[best]) {
                continue;
            }
            boolean innermost = true;
            for (int other = 0; other < loops.size() && innermost; other++) {
                innermost = other == loop || !considered.test(other)
                        || loops.get(other).header() == loops.get(loop).header()
                        || !loops.get(loop).blocks().get(loops.get(other).header())
                        || totals[other] < COLD_NESTED_SHARE * totals[loop];
            }
            if (innermost) {
                best = loop;
            }
        }
        return best;
    }

    private static IssueSchedule build(ControlFlowGraph controlFlow, RegisterModel registers, BranchModel branches,
            InstructionCosts costs, long[] samples, BitSet region, int entry, int loop, int sveVectorBytes) {
        return build(controlFlow, registers, branches, costs, samples, region, entry, loop, sveVectorBytes,
                MemoryLocations.of(controlFlow, registers));
    }

    private static IssueSchedule build(ControlFlowGraph controlFlow, RegisterModel registers, BranchModel branches,
            InstructionCosts costs, long[] samples, BitSet region, int entry, int loop, int sveVectorBytes,
            MemoryLocations memory) {
        if (sveVectorBytes < 16 || sveVectorBytes > 256 || Integer.bitCount(sveVectorBytes) != 1) {
            throw new IllegalArgumentException("SVE vectors are 16 to 256 bytes, a power of two: " + sveVectorBytes);
        }
        IssueSchedule schedule = new IssueSchedule(controlFlow, registers, branches, costs, samples, region, entry,
                loop, sveVectorBytes, memory, false);
        if (!controlFlow.blocks().isEmpty()) {
            schedule.scheduleBlocks();
            for (BackEdge edge : schedule.backEdges) {
                schedule.closeIteration(edge);
            }
        }
        return schedule;
    }

    /**
     * Moves the loop control of the iteration a back-edge closes after the rest of it: the
     * branch, and the instructions of its block whose only uses in the iteration are the
     * branch's control (the compare, the induction variable's update), start once every other
     * instruction from the loop's first row has finished. Out of order they would run as soon
     * as they dispatch, but the branch is what ends the iteration.
     */
    private void closeIteration(BackEdge edge) {
        // The rows from the loop's first back to the branch, on the way in to each.
        int length = 0;
        boolean reached = false;
        for (int r = edge.fromRow(); r >= 0; r = rows.get(r).previous()) {
            length++;
            if (r == edge.toRow()) {
                reached = true;
                break;
            }
        }
        if (!reached) {
            return;
        }
        int[] path = new int[length];
        int p = length;
        for (int r = edge.fromRow(); p > 0; r = rows.get(r).previous()) {
            path[--p] = r;
        }
        // Positions in the path, by row; the latch: the path's last rows in the branch's block.
        int[] position = new int[rows.size()];
        Arrays.fill(position, -1);
        for (int k = 0; k < length; k++) {
            position[path[k]] = k;
        }
        int latchBlock = rows.get(edge.fromRow()).block();
        boolean[] latch = new boolean[length];
        for (int k = length - 1; k >= 0 && rows.get(path[k]).block() == latchBlock; k--) {
            latch[k] = true;
        }
        // Loop control: the branch, and latch rows all of whose users on the path are loop
        // control (each counts the users not yet in it): the least set closed under that,
        // which a work list reaches in any order.
        int[] waitingFor = new int[length];
        int[][] usersOf = new int[length][];
        int[] userCount = new int[length];
        for (int k = 0; k < length; k++) {
            Row row = rows.get(path[k]);
            for (int pass = 0; pass < 2; pass++) {
                int[] producers = pass == 0 ? row.dependencies() : row.addressDependencies();
                for (int producer : producers) {
                    int at = position[producer];
                    if (at >= 0 && latch[at]) {
                        if (usersOf[at] == null) {
                            usersOf[at] = new int[4];
                        } else if (userCount[at] == usersOf[at].length) {
                            usersOf[at] = Arrays.copyOf(usersOf[at], userCount[at] * 2);
                        }
                        // A user counts once, however many of its reads the row wrote.
                        boolean known = false;
                        for (int u = 0; u < userCount[at] && !known; u++) {
                            known = usersOf[at][u] == k;
                        }
                        if (!known) {
                            usersOf[at][userCount[at]++] = k;
                            waitingFor[at]++;
                        }
                    }
                }
            }
        }
        boolean[] control = new boolean[length];
        int[] work = new int[length];
        int pending = 0;
        int branch = length - 1;
        control[branch] = true;
        work[pending++] = branch;
        while (pending > 0) {
            int done = work[--pending];
            // Every latch row it uses has one user fewer outside loop control.
            Row row = rows.get(path[done]);
            for (int pass = 0; pass < 2; pass++) {
                int[] producers = pass == 0 ? row.dependencies() : row.addressDependencies();
                for (int producer : producers) {
                    int at = position[producer];
                    if (at < 0 || !latch[at] || control[at] || !isUserOf(usersOf[at], userCount[at], done)) {
                        continue;
                    }
                    if (--waitingFor[at] == 0) {
                        control[at] = true;
                        work[pending++] = at;
                    }
                }
            }
        }
        int bodyEnd = 0;
        for (int k = 0; k < length; k++) {
            if (!control[k]) {
                bodyEnd = Math.max(bodyEnd, rows.get(path[k]).end());
            }
        }
        for (int k = 0; k < length; k++) {
            if (!control[k]) {
                continue;
            }
            int r = path[k];
            Row row = rows.get(r);
            int start = Math.max(row.start(), bodyEnd);
            for (int producer : row.dependencies()) {
                start = Math.max(start, rows.get(producer).end());
            }
            double[] used = usedByOthers(path, r);
            double reciprocal = row.cost().map(InstructionCosts.Cost::reciprocalThroughput).orElse(1.0);
            double share = Math.min(1, reciprocal);
            int span = Math.max(1, (int) Math.ceil(reciprocal - EPSILON));
            while (!fits(used, start, span, share)) {
                start++;
            }
            rows.set(r, row.shifted(start - row.start()));
        }
    }

    // Whether `user` is one of the first `count` of `users` (a handful).
    private static boolean isUserOf(int[] users, int count, int user) {
        for (int u = 0; u < count; u++) {
            if (users[u] == user) {
                return true;
            }
        }
        return false;
    }

    // The share of each cycle the starts of the path's other rows of row r's kind use, for
    // as long as r's own start would hold a unit: by cycle, summed in path order.
    private double[] usedByOthers(int[] path, int r) {
        Row row = rows.get(r);
        double reciprocal = row.cost().map(InstructionCosts.Cost::reciprocalThroughput).orElse(1.0);
        // The same kind: the same mnemonic and reciprocal throughput, as decoded() numbers them.
        int kind = decoded(row.instruction()).kindId();
        double share = Math.min(1, reciprocal);
        int span = Math.max(1, (int) Math.ceil(reciprocal - EPSILON));
        int cycles = 0;
        for (int other : path) {
            if (other != r && decoded(rows.get(other).instruction()).kindId() == kind) {
                cycles = Math.max(cycles, rows.get(other).start() + span);
            }
        }
        double[] used = new double[cycles];
        for (int other : path) {
            Row o = rows.get(other);
            if (other != r && decoded(o.instruction()).kindId() == kind) {
                for (int c = o.start(); c < o.start() + span; c++) {
                    used[c] += share;
                }
            }
        }
        return used;
    }

    /**
     * The share of each cycle the starts of one kind have used, from {@code base}: a state
     * never starts an instruction before its dispatch cycle, which only increases, so a copy
     * keeps only the cycles from there.
     */
    private static final class Usage {
        private static final double[] NONE = new double[0];
        final Object owner;
        private int base;
        private double[] shares;

        Usage(Object owner, int base) {
            this.owner = owner;
            this.base = base;
            this.shares = NONE;
        }

        private Usage(Object owner, int base, double[] shares) {
            this.owner = owner;
            this.base = base;
            this.shares = shares;
        }

        // A copy owned by `owner`, without the cycles before `from`.
        Usage from(Object owner, int from) {
            int start = Math.max(base, from);
            int end = base + shares.length;
            return start >= end ? new Usage(owner, from)
                    : new Usage(owner, start, Arrays.copyOfRange(shares, start - base, end - base));
        }

        double get(int cycle) {
            int i = cycle - base;
            return i >= 0 && i < shares.length ? shares[i] : 0.0;
        }

        void add(int cycle, double share) {
            if (shares.length == 0) {
                base = cycle;
                shares = new double[8];
            } else if (cycle < base) {
                double[] grown = new double[shares.length + (base - cycle)];
                System.arraycopy(shares, 0, grown, base - cycle, shares.length);
                shares = grown;
                base = cycle;
            } else if (cycle - base >= shares.length) {
                shares = Arrays.copyOf(shares, Math.max(shares.length * 2, cycle - base + 1));
            }
            shares[cycle - base] += share;
        }
    }

    // Whether row r can start at `start` beside the other rows of its kind on the path.
    // The scheduling state at the end of a block, copied by each block it leads to.
    private static final class State {
        // By name id: the cycle each register or location is ready in (0 before it is
        // written), and 1 + the row on this path that last wrote it (0 for none).
        int[] ready = new int[32];
        int[] writer = new int[32];
        // The row that last set the condition flags.
        int flagWriter = -1;
        // Per kind of instruction (by kind id), the share of each cycle its starts have used.
        // Shared with copies until written (copy on write): a block uses few of the kinds.
        Usage[] used = new Usage[16];
        // Marks the usages this state may write in place; replaced when copied, so the
        // copy and the original both copy a shared usage before writing it.
        Object owner = new Object();
        int lastRow = -1;
        int dispatchCycle;
        int dispatched;

        // The usage of a kind to write to, this state's own.
        Usage usageToWrite(int kind) {
            if (kind >= used.length) {
                used = Arrays.copyOf(used, Math.max(kind + 1, used.length * 2));
            }
            Usage usage = used[kind];
            if (usage == null) {
                usage = new Usage(owner, dispatchCycle);
                used[kind] = usage;
            } else if (usage.owner != owner) {
                usage = usage.from(owner, dispatchCycle);
                used[kind] = usage;
            }
            return usage;
        }

        int ready(int name) {
            return name < ready.length ? ready[name] : 0;
        }

        // The row that last wrote a name on this path, or -1.
        int writer(int name) {
            return name < writer.length ? writer[name] - 1 : -1;
        }

        // Forgets when the given names are ready and which rows wrote them, as if never written.
        void forget(BitSet names) {
            for (int name = names.nextSetBit(0); name >= 0 && name < ready.length; name = names.nextSetBit(name + 1)) {
                ready[name] = 0;
                writer[name] = 0;
            }
        }

        void write(int name, int readyCycle, int row) {
            if (name >= ready.length) {
                int length = Math.max(name + 1, ready.length * 2);
                ready = Arrays.copyOf(ready, length);
                writer = Arrays.copyOf(writer, length);
            }
            ready[name] = readyCycle;
            writer[name] = row + 1;
        }

        State copy() {
            State copy = new State();
            copy.ready = ready.clone();
            copy.writer = writer.clone();
            copy.flagWriter = flagWriter;
            copy.used = used.clone();
            owner = new Object();
            copy.lastRow = lastRow;
            copy.dispatchCycle = dispatchCycle;
            copy.dispatched = dispatched;
            return copy;
        }
    }

    // The region's forward successors of a block, by index; computed once per block.
    // Ascending and distinct; shared, so not to be changed.
    private int[] forwardSuccessors(int block) {
        int[] cached = forwardSuccessors[block];
        if (cached != null) {
            return cached;
        }
        int[] successors = controlFlow.blocks().get(block).successors();
        int[] next = new int[successors.length];
        int count = 0;
        for (int successor : successors) {
            if (region.get(successor) && !controlFlow.isRetreating(block, successor) && !contains(next, count, successor)) {
                next[count++] = successor;
            }
        }
        cached = count == 0 ? NONE : Arrays.copyOf(next, count);
        Arrays.sort(cached);
        forwardSuccessors[block] = cached;
        return cached;
    }

    private long blockSamples(int block) {
        return blockSamples[block];
    }

    // Each block's samples, summed once.
    private static long[] blockSamples(ControlFlowGraph controlFlow, long[] samples) {
        long[] totals = new long[controlFlow.blocks().size()];
        for (ControlFlowGraph.BasicBlock b : controlFlow.blocks()) {
            long total = 0;
            for (int i = b.start(); i < b.end(); i++) {
                total += samples[i];
            }
            totals[b.index()] = total;
        }
        return totals;
    }

    // Schedules each block reachable from the entry once, in a depth-first topological order
    // of the forward edges, each from its hottest predecessor's state; then the arms and links.
    private void scheduleBlocks() {
        int count = controlFlow.blocks().size();
        BitSet reachable = forwardReach(entry);
        greyedBlocks = greyedBlocks(reachable);
        // Each block's forward predecessors among the reachable, in ascending order, and how
        // many are still to be scheduled.
        int[] waiting = new int[count];
        for (int b = reachable.nextSetBit(0); b >= 0; b = reachable.nextSetBit(b + 1)) {
            for (int successor : forwardSuccessors(b)) {
                waiting[successor]++;
            }
        }
        int[][] predecessors = new int[count][];
        int[] found = new int[count];
        for (int b = 0; b < count; b++) {
            predecessors[b] = waiting[b] == 0 ? NONE : new int[waiting[b]];
        }
        for (int b = reachable.nextSetBit(0); b >= 0; b = reachable.nextSetBit(b + 1)) {
            for (int successor : forwardSuccessors(b)) {
                predecessors[successor][found[successor]++] = b;
            }
        }
        State[] ends = new State[count];
        long[] heat = new long[count];
        // The blocks ready to schedule, a stack: its top, the last pushed, is ready[size - 1].
        // A block is pushed once, when its last predecessor is scheduled.
        int[] ready = new int[Math.max(1, count)];
        int readyCount = 0;
        ready[readyCount++] = entry;
        int segment = 0;
        while (readyCount > 0) {
            if (rows.size() >= MAXIMUM_ROWS) {
                truncated = true;
                break;
            }
            // Depth first, except that a spliced stub's copy is finished before going on
            // from its return, so each copy's rows are together (its other paths, such as
            // a deoptimisation that never returns, aren't left until after the caller).
            int at = readyCount - 1;
            if (segment > 0) {
                for (int k = readyCount - 1; k >= 0; k--) {
                    if (controlFlow.segment(ready[k]) == segment) {
                        at = k;
                        break;
                    }
                }
            }
            int block = ready[at];
            System.arraycopy(ready, at + 1, ready, at, readyCount - at - 1);
            readyCount--;
            segment = controlFlow.segment(block);
            // The hottest way in: most samples, then not greyed, then the first.
            int from = -1;
            for (int predecessor : predecessors[block]) {
                if (from < 0 || heat[predecessor] > heat[from]
                        || heat[predecessor] == heat[from] && greyedBlocks[from] && !greyedBlocks[predecessor]) {
                    from = predecessor;
                }
            }
            State state = from < 0 ? new State() : ends[from].copy();
            heat[block] = (from < 0 ? 0 : heat[from]) + blockSamples(block);
            ControlFlowGraph.BasicBlock current = controlFlow.blocks().get(block);
            int[] successors = current.successors();
            int[] exits = new int[successors.length];
            int exitCount = 0;
            for (int successor : successors) {
                if (!region.get(successor) && !contains(exits, exitCount, successor)) {
                    exits[exitCount++] = successor;
                }
            }
            exits = exitCount == 0 ? NONE : Arrays.copyOf(exits, exitCount);
            int first = rows.size();
            for (int i = current.start(); i < current.end(); i++) {
                schedule(i, block, state, greyedBlocks[block], i == current.end() - 1 ? exits : NONE);
            }
            int last = rows.size() - 1;
            firstRows[block] = first;
            lastRows[block] = last;
            spans.add(new BlockSpan(block, first, last));
            for (int successor : current.successors()) {
                if (region.get(successor) && controlFlow.isRetreating(block, successor)
                        && firstRows[successor] >= 0) {
                    backEdges.add(new BackEdge(last, firstRows[successor]));
                }
            }
            ends[block] = state;
            int[] next = forwardSuccessors(block);
            for (int s = next.length - 1; s >= 0; s--) {
                if (--waiting[next[s]] == 0) {
                    ready[readyCount++] = next[s];
                }
            }
        }
        for (int block = 0; block < firstRows.length; block++) {
            if (firstRows[block] < 0) {
                continue;
            }
            for (int successor : forwardSuccessors(block)) {
                if (firstRows[successor] >= 0) {
                    links.add(new Link(lastRows[block], firstRows[successor]));
                }
            }
        }
        links.sort(Comparator.comparingInt(Link::fromRow).thenComparingInt(Link::toRow));
        buildArms(reachable);
    }

    // Each arm of a fork's own blocks: reachable from it along forward edges, from no
    // sibling; computed once per fork (greying and the arms both need them).
    private List<BitSet> ownBlocks(int fork) {
        List<BitSet> own = ownBlocks[fork];
        if (own == null) {
            own = ownBlocks(forwardSuccessors(fork));
            ownBlocks[fork] = own;
        }
        return own;
    }

    private List<BitSet> ownBlocks(int[] next) {
        List<BitSet> reached = new ArrayList<>();
        for (int successor : next) {
            reached.add(forwardReach(successor));
        }
        List<BitSet> own = new ArrayList<>();
        for (int s = 0; s < next.length; s++) {
            BitSet mine = (BitSet) reached.get(s).clone();
            for (int other = 0; other < next.length; other++) {
                if (other != s) {
                    mine.andNot(reached.get(other));
                }
            }
            own.add(mine);
        }
        return own;
    }

    // Whether any of the blocks has samples, a word at a time.
    private boolean hasSamples(BitSet blocks) {
        return blocks.intersects(sampledBlocks);
    }

    // The blocks of arms without samples whose siblings were taken: a sibling has samples
    // on its own blocks, or goes straight to where the arms join (no blocks of its own) and
    // the code from there has samples. That is how C2 lays out a rare path, such as the
    // nmethod entry barrier's call into StubRoutines' method_entry_barrier, which branches
    // back to the method's body: without the second case it was charted as if taken.
    private boolean[] greyedBlocks(BitSet reachable) {
        boolean[] greyed = new boolean[controlFlow.blocks().size()];
        for (int fork = reachable.nextSetBit(0); fork >= 0; fork = reachable.nextSetBit(fork + 1)) {
            int[] next = forwardSuccessors(fork);
            if (next.length < 2) {
                continue;
            }
            List<BitSet> own = ownBlocks(fork);
            boolean[] taken = new boolean[next.length];
            for (int s = 0; s < next.length; s++) {
                taken[s] = own.get(s).isEmpty() ? hasSamples(forwardReach(next[s])) : hasSamples(own.get(s));
            }
            for (int s = 0; s < next.length; s++) {
                boolean siblingTaken = false;
                for (int other = 0; other < next.length; other++) {
                    siblingTaken |= other != s && taken[other];
                }
                BitSet mine = own.get(s);
                if (siblingTaken && !mine.isEmpty() && !hasSamples(mine)) {
                    for (int b = mine.nextSetBit(0); b >= 0; b = mine.nextSetBit(b + 1)) {
                        greyed[b] = true;
                    }
                }
            }
        }
        return greyed;
    }

    private void buildArms(BitSet reachable) {
        // Each arm's fields but its depth, in the order found; its blocks as a list.
        List<int[]> fields = new ArrayList<>();
        List<int[]> blocksOf = new ArrayList<>();
        long[] samplesOf = new long[8];
        // How many arms' own blocks each block is among.
        int[] covering = new int[controlFlow.blocks().size()];
        int[] blocks = new int[controlFlow.blocks().size()];
        for (int fork = reachable.nextSetBit(0); fork >= 0; fork = reachable.nextSetBit(fork + 1)) {
            int[] next = forwardSuccessors(fork);
            if (next.length < 2 || firstRows[fork] < 0) {
                continue;
            }
            List<BitSet> own = ownBlocks(fork);
            for (int s = 0; s < next.length; s++) {
                BitSet mine = own.get(s);
                int blockCount = 0;
                int firstRow = Integer.MAX_VALUE;
                int lastRow = -1;
                long samples = 0;
                for (int b = mine.nextSetBit(0); b >= 0; b = mine.nextSetBit(b + 1)) {
                    samples += blockSamples(b);
                    if (firstRows[b] >= 0) {
                        blocks[blockCount++] = b;
                        firstRow = Math.min(firstRow, firstRows[b]);
                        lastRow = Math.max(lastRow, lastRows[b]);
                    }
                }
                if (blockCount == 0) {
                    continue;
                }
                for (int k = 0; k < blockCount; k++) {
                    covering[blocks[k]]++;
                }
                if (fields.size() == samplesOf.length) {
                    samplesOf = Arrays.copyOf(samplesOf, samplesOf.length * 2);
                }
                samplesOf[fields.size()] = samples;
                fields.add(new int[] {controlFlow.blocks().get(fork).end() - 1, next[s], firstRow, lastRow});
                blocksOf.add(Arrays.copyOf(blocks, blockCount));
            }
        }
        // Depth: the other arms whose own blocks contain this arm's first block.
        for (int a = 0; a < fields.size(); a++) {
            int[] f = fields.get(a);
            int target = f[1];
            int depth = covering[target] - (contains(blocksOf.get(a), target) ? 1 : 0);
            arms.add(new Arm(f[0], target, blocksOf.get(a), f[2], f[3], samplesOf[a], greyedBlocks[target], depth));
        }
        arms.sort(Comparator.comparingInt(Arm::depth).reversed().thenComparingInt(Arm::firstRow));
    }

    private void schedule(int index, int block, State state, boolean greyed, int[] exits) {
        Instruction instruction = controlFlow.instructions().get(index);
        Optional<InstructionCosts.Cost> c = cost[index];
        InstructionCosts.Cost known = c.orElse(null);
        int latency = known == null ? 1 : known.latency();
        double reciprocal = known == null ? 1.0 : known.reciprocalThroughput();
        int microOps = Math.max(1, known == null ? 1 : known.microOps());
        Decoded decoded = decoded(index);
        RegisterUsage usage = decoded.usage();
        // Dispatch, in order, at most the dispatch width's micro-ops a cycle.
        int width = Math.max(1, costs.dispatchWidth());
        if (state.dispatched > 0 && state.dispatched + microOps > width) {
            state.dispatchCycle++;
            state.dispatched = 0;
        }
        state.dispatched += microOps;
        int start = state.dispatchCycle;
        int loadStart = -1;
        int loadCycles = 0;
        // Dependencies in the order first met, each once: a handful, so a linear check.
        int dependencyCount = 0;
        int addressCount = 0;
        if (usage.known()) {
            boolean split = decoded.split();
            // A load of a location stored earlier waits for the store: forwarded from it.
            int[] loaded = loadedLocations(index);
            if (split) {
                // The load waits for its address; the operation for the load and the rest.
                loadStart = start;
                for (int read : decoded.loadInputIds()) {
                    loadStart = Math.max(loadStart, state.ready(read));
                }
                for (int name : loaded) {
                    loadStart = Math.max(loadStart, state.ready(name));
                    int writer = state.writer(name);
                    if (writer >= 0) {
                        addressCount = addOnce(true, addressCount, writer);
                    }
                }
                loadCycles = Math.min(costs.loadLatency(), latency - 1);
                start = loadStart + loadCycles;
            } else {
                for (int name : loaded) {
                    start = Math.max(start, state.ready(name));
                    int writer = state.writer(name);
                    if (writer >= 0) {
                        dependencyCount = addOnce(false, dependencyCount, writer);
                    }
                }
            }
            int[] reads = decoded.reads();
            boolean[] readIsLoadInput = decoded.readIsLoadInput();
            for (int r = 0; r < reads.length; r++) {
                start = Math.max(start, state.ready(reads[r]));
                int writer = state.writer(reads[r]);
                if (writer >= 0) {
                    if (split && readIsLoadInput[r]) {
                        addressCount = addOnce(true, addressCount, writer);
                    } else {
                        dependencyCount = addOnce(false, dependencyCount, writer);
                    }
                }
            }
        } else {
            for (int ready : state.ready) {
                start = Math.max(start, ready);
            }
        }
        // A conditional branch on the flags waits for the instruction that set them.
        if (instruction.kind() == InstructionKind.CONDITIONAL_BRANCH && !branches.testsRegister(instruction)
                && state.flagWriter >= 0) {
            dependencyCount = addOnce(false, dependencyCount, state.flagWriter);
            start = Math.max(start, rows.get(state.flagWriter).end());
        }
        // Throughput: an instruction takes rtput of a cycle (at most 1 per cycle), for
        // ceil(rtput) cycles.
        // Forms of one mnemonic can cost differently (add with a shift): a kind is both.
        Usage used = state.usageToWrite(decoded.kindId());
        double share = Math.min(1, reciprocal);
        int span = Math.max(1, (int) Math.ceil(reciprocal - EPSILON));
        while (!fits(used, start, span, share)) {
            start++;
        }
        for (int cycle = start; cycle < start + span; cycle++) {
            used.add(cycle, share);
        }
        int cycles = Math.max(1, latency - loadCycles);
        // A change of frame invalidates the slots named outside loops, before this
        // instruction's own stores are recorded.
        if (memory.changesFrame(index) || !usage.known()) {
            state.forget(names.outsideSlots);
        }
        rows.add(new Row(index, block, start, latency, cycles, loadStart, loadCycles, decoded.lanes(),
                samples[index], c, greyed, exits, state.lastRow, copied(dependencyScratch, dependencyCount),
                copied(addressScratch, addressCount)));
        state.lastRow = rows.size() - 1;
        if (usage.known()) {
            for (int write : decoded.writes()) {
                state.write(write, start + cycles, state.lastRow);
            }
        } else {
            for (int write : names.registers(registers.numbered(index).writes())) {
                state.write(write, start + cycles, state.lastRow);
            }
        }
        for (int location : storedLocations(index)) {
            state.write(location, start + cycles, state.lastRow);
        }
        if (branches.setsFlags(instruction)) {
            state.flagWriter = state.lastRow;
        }
    }

    // Appends a row to the dependencies (or, if address, the address dependencies) being
    // collected, unless already there; returns the new count.
    private int addOnce(boolean address, int count, int row) {
        int[] into = address ? addressScratch : dependencyScratch;
        for (int k = 0; k < count; k++) {
            if (into[k] == row) {
                return count;
            }
        }
        if (count == into.length) {
            into = Arrays.copyOf(into, count * 2);
            if (address) {
                addressScratch = into;
            } else {
                dependencyScratch = into;
            }
        }
        into[count] = row;
        return count + 1;
    }

    private static int[] copied(int[] rows, int count) {
        return count == 0 ? NONE : Arrays.copyOf(rows, count);
    }

    // [pk]\d+, by hand: it is asked of every register a load reads.
    static boolean isPredicate(String register) {
        int length = register.length();
        if (length < 2 || register.charAt(0) != 'p' && register.charAt(0) != 'k') {
            return false;
        }
        for (int i = 1; i < length; i++) {
            if (register.charAt(i) < '0' || register.charAt(i) > '9') {
                return false;
            }
        }
        return true;
    }

    private static boolean fits(Usage used, int start, int span, double share) {
        for (int c = start; c < start + span; c++) {
            if (used.get(c) + share > 1 + EPSILON) {
                return false;
            }
        }
        return true;
    }

    private static boolean fits(double[] used, int start, int span, double share) {
        for (int c = start; c < start + span; c++) {
            if ((c < used.length ? used[c] : 0.0) + share > 1 + EPSILON) {
                return false;
            }
        }
        return true;
    }

    /**
     * The 64-bit elements an instruction's widest register holds, SVE vectors taken as 128
     * bits: see {@link #lanes(Instruction, int)}.
     */
    public static int lanes(Instruction instruction) {
        return lanes(instruction, DEFAULT_SVE_VECTOR_BYTES);
    }

    /**
     * The 64-bit elements an instruction's widest register holds: 8 for zmm, 4 for ymm, 2
     * for xmm and 128-bit AArch64 vectors, {@code sveVectorBytes / 8} for SVE's {@code z}
     * registers, 1 for everything scalar, including scalar SSE ({@code addsd xmm0, xmm1}).
     */
    public static int lanes(Instruction instruction, int sveVectorBytes) {
        return lanes(laneClass(instruction), sveVectorBytes);
    }

    /** The lanes of an instruction of {@link #laneClass} {@code laneClass}: SVE's at {@code sveVectorBytes}. */
    static int lanes(int laneClass, int sveVectorBytes) {
        return laneClass == SVE_LANES ? sveVectorBytes / 8 : laneClass;
    }

    // The lane class of an instruction naming an SVE vector register, whose lanes are the
    // vector length's.
    static final int SVE_LANES = 0;

    /**
     * {@link #lanes(Instruction, int)} before the SVE vector length is known: the lanes, or
     * {@link #SVE_LANES} for an instruction naming a {@code z} register. It depends only on
     * the instruction's encoding, so it can be remembered by encoding.
     */
    static int laneClass(Instruction instruction) {
        if (!instruction.hasOperandList()) {
            return 1;
        }
        int x86 = x86LaneClass(instruction);
        if (x86 > 0) {
            return x86;
        }
        int bytes = Aarch64Operands.vectorBytes(instruction);
        return bytes == Aarch64Operands.SCALABLE ? SVE_LANES : bytes == 16 ? 2 : 1;
    }

    // The lanes of an instruction naming x86 vector registers or accessing a vector in memory
    // ({@code xmmword ptr}): 8 for zmm, 4 for ymm, 2 for xmm unless scalar SSE; 0 if it names
    // none.
    private static int x86LaneClass(Instruction instruction) {
        int widest = 0;
        boolean xmmword = false;
        for (int i = 0, count = instruction.operandCount(); i < count; i++) {
            Operand operand = instruction.operand(i);
            if (operand instanceof Operand.Masked masked) {
                operand = masked.operand();
            }
            if (operand instanceof Operand.Register register) {
                widest = Math.max(widest, x86Lanes(register));
            } else if (operand instanceof Operand.Pointer pointer) {
                if (pointer.index() != null) {
                    widest = Math.max(widest, x86Lanes(pointer.index()));
                }
                switch (pointer.size()) {
                    case 64 -> widest = Math.max(widest, 8);
                    case 32 -> widest = Math.max(widest, 4);
                    case 16 -> {
                        widest = Math.max(widest, 2);
                        xmmword = true;
                    }
                    default -> { }
                }
            }
        }
        if (widest != 2) {
            return widest;
        }
        String mnemonic = instruction.mnemonic().toLowerCase(Locale.ROOT);
        boolean scalar = mnemonic.endsWith("ss") || mnemonic.endsWith("sd") || mnemonic.equals("movq")
                || mnemonic.equals("movd") || mnemonic.equals("vmovq") || mnemonic.equals("vmovd")
                || mnemonic.startsWith("cvtsi2") || mnemonic.startsWith("vcvtsi2")
                || mnemonic.startsWith("cvtts") || mnemonic.startsWith("cvts");
        return scalar && !xmmword ? 1 : 2;
    }

    private static int x86Lanes(Operand.Register register) {
        return switch (register.bank()) {
            case X86Registers.ZMM -> 8;
            case X86Registers.YMM -> 4;
            case X86Registers.XMM -> 2;
            default -> 0;
        };
    }

    // Paths from each block to the region's end, along forward edges, saturating.
    private long[] countPaths() {
        int[] order = controlFlow.reversePostorder();
        long[] count = new long[controlFlow.blocks().size()];
        for (int i = order.length - 1; i >= 0; i--) {
            int block = order[i];
            if (!region.get(block)) {
                continue;
            }
            long total = 0;
            for (int successor : controlFlow.blocks().get(block).successors()) {
                if (region.get(successor) && !controlFlow.isRetreating(block, successor)) {
                    total = saturatingAdd(total, count[successor]);
                }
            }
            count[block] = Math.max(1, total);
        }
        return count;
    }

    private static long saturatingAdd(long a, long b) {
        long sum = a + b;
        return sum < 0 ? Long.MAX_VALUE : sum;
    }

    // The blocks reachable from a block along the region's forward edges, itself included;
    // shared, so not to be modified. Forward edges form a DAG, so each block's set is the
    // union of its successors', computed once, successors first (an explicit stack: chains
    // of blocks can be long).
    private BitSet forwardReach(int from) {
        if (forwardReach[from] != null) {
            return forwardReach[from];
        }
        int[] stack = new int[16];
        int depth = 0;
        stack[depth++] = from;
        while (depth > 0) {
            int block = stack[depth - 1];
            boolean pending = false;
            for (int successor : forwardSuccessors(block)) {
                if (forwardReach[successor] == null) {
                    if (depth == stack.length) {
                        stack = Arrays.copyOf(stack, depth * 2);
                    }
                    stack[depth++] = successor;
                    pending = true;
                }
            }
            if (pending) {
                continue;
            }
            depth--;
            if (forwardReach[block] == null) {
                BitSet reached = new BitSet();
                reached.set(block);
                for (int successor : forwardSuccessors(block)) {
                    reached.or(forwardReach[successor]);
                }
                forwardReach[block] = reached;
            }
        }
        return forwardReach[from];
    }

    public ControlFlowGraph controlFlow() {
        return controlFlow;
    }

    /** The block the region starts at: the loop's header, or the method's entry. */
    public int entry() {
        return entry;
    }

    /** The loop the region is one iteration of (an index in {@link ControlFlowGraph#loops()}), or -1 for the method. */
    public int loop() {
        return loop;
    }

    /**
     * The width of the chart of these rows, in cycles: the latest cycle a bar ends in, at
     * least 1.
     */
    public static int width(List<Row> rows) {
        int cycles = 1;
        for (Row row : rows) {
            cycles = Math.max(cycles, row.end());
        }
        return cycles;
    }

    /**
     * The paths through the scheduled blocks, from the entry to a block with no scheduled
     * forward successor, each as its rows; at most {@code limit} of them.
     */
    public List<int[]> pathRows(int limit) {
        List<int[]> paths = new ArrayList<>();
        if (firstRows[entry] < 0) {
            return paths;
        }
        enumerate(entry, new int[firstRows.length], 0, block -> true, block -> !hasScheduledSuccessor(block, b -> true),
                paths, limit);
        return paths;
    }

    // Whether a block has a scheduled forward successor that `allowed` accepts.
    private boolean hasScheduledSuccessor(int block, java.util.function.IntPredicate allowed) {
        for (int successor : forwardSuccessors(block)) {
            if (firstRows[successor] >= 0 && allowed.test(successor)) {
                return true;
            }
        }
        return false;
    }

    // Depth-first: every path from `block` through blocks `allowed` accepts to one `isEnd`
    // accepts, after the `depth` blocks of `blocks` on the way to it (a path visits a block
    // at most once: forward edges only).
    private void enumerate(int block, int[] blocks, int depth, java.util.function.IntPredicate allowed,
            java.util.function.IntPredicate isEnd, List<int[]> paths, int limit) {
        if (paths.size() >= limit) {
            return;
        }
        blocks[depth++] = block;
        if (isEnd.test(block)) {
            paths.add(rowsOf(blocks, depth));
        } else {
            for (int successor : forwardSuccessors(block)) {
                if (firstRows[successor] >= 0 && allowed.test(successor)) {
                    enumerate(successor, blocks, depth, allowed, isEnd, paths, limit);
                }
            }
        }
    }

    // The rows of the first `count` of `blocks`, in order.
    private int[] rowsOf(int[] blocks, int count) {
        int length = 0;
        for (int k = 0; k < count; k++) {
            length += lastRows[blocks[k]] - firstRows[blocks[k]] + 1;
        }
        int[] path = new int[length];
        int at = 0;
        for (int k = 0; k < count; k++) {
            for (int r = firstRows[blocks[k]]; r <= lastRows[blocks[k]]; r++) {
                path[at++] = r;
            }
        }
        return path;
    }

    // Whether a block ends an iteration: it branches back to the region's entry.
    private boolean isLatch(int block) {
        int last = lastRows[block];
        for (BackEdge edge : backEdges) {
            if (edge.fromRow() == last && edge.toRow() == firstRows[entry]) {
                return true;
            }
        }
        return false;
    }

    /**
     * The instructions per cycle the schedule infers, for each path the samples say is taken:
     * a path's instructions over the cycles it takes in a steady state ({@link
     * #steadyCycles}), iterations overlapped and control flow latency hidden, unlike the
     * chart, which draws one iteration on its own. A path is a walk through the scheduled
     * blocks from the entry: blocks of {@linkplain Row#greyed() greyed} arms (no samples,
     * while a sibling has some) aren't taken. In a loop, a path ends at a block branching
     * back to the loop's first block, if any taken path does; else at a block with no
     * successor. With more than {@link #MAXIMUM_PATHS} taken paths, the range is the hottest
     * path's alone. Empty if there are no rows.
     */
    public Optional<InferredIpc> inferredIpc() {
        if (rows.isEmpty() || firstRows[entry] < 0) {
            return Optional.empty();
        }
        java.util.function.IntPredicate taken = block -> !greyedBlocks[block];
        java.util.function.IntPredicate latch = this::isLatch;
        java.util.function.IntPredicate sink = block -> !hasScheduledSuccessor(block, taken);
        java.util.function.IntPredicate isEnd = loop >= 0 && count(taken, latch) > 0 ? latch : sink;
        long takenPaths = count(taken, isEnd);
        List<int[]> paths = new ArrayList<>();
        if (takenPaths <= MAXIMUM_PATHS) {
            enumerate(entry, new int[firstRows.length], 0, taken, isEnd, paths, MAXIMUM_PATHS);
        } else {
            int[] hottest = new int[firstRows.length];
            paths.add(rowsOf(hottest, hottestPath(taken, isEnd, hottest)));
        }
        List<InferredIpc.Path> measured = new ArrayList<>();
        for (int[] path : paths) {
            List<Row> pathRows = new ArrayList<>(path.length);
            long pathSamples = 0;
            for (int r : path) {
                pathRows.add(rows.get(r));
                pathSamples += rows.get(r).samples();
            }
            boolean iterates = iterates(path);
            int iterations = iterates ? Math.max(MINIMUM_ITERATIONS, Math.min(MAXIMUM_ITERATIONS,
                    SIMULATED_ROWS / path.length)) & ~1 : 1;
            double cycles = steadyCycles(path, iterations, false);
            // As if every indexed access met the last one of its location (hist[x]++ with
            // one key): only where the path has some.
            double repeated = indexedAccesses(path) ? Math.max(cycles, steadyCycles(path, iterations, true)) : cycles;
            measured.add(new InferredIpc.Path(path, cycles, width(pathRows), iterates, pathSamples, repeated));
        }
        long regionSamples = 0;
        for (int b = 0; b < firstRows.length; b++) {
            if (firstRows[b] >= 0) {
                regionSamples += blockSamples(b);
            }
        }
        Instruction first = controlFlow.instructions().get(controlFlow.blocks().get(entry).start());
        return Optional.of(new InferredIpc(loop >= 0, first.address(), measured, takenPaths, paths(), regionSamples,
                Math.max(1, costs.dispatchWidth())));
    }

    // Whether a path's instructions access an indexed location: one whose accesses meet only
    // when their indexes do.
    private boolean indexedAccesses(int[] path) {
        if (!memory.anyIndexed()) {
            return false;
        }
        for (int r : path) {
            int instruction = rows.get(r).instruction();
            if (memory.loads(instruction, true).length > memory.loads(instruction, false).length) {
                return true;
            }
        }
        return false;
    }

    // The paths from the entry through `allowed` blocks to an `isEnd` block, saturating;
    // blocks in the reverse of the order they were scheduled in, which is topological.
    private long count(java.util.function.IntPredicate allowed, java.util.function.IntPredicate isEnd) {
        // By block; 0 for blocks not scheduled.
        long[] counts = new long[firstRows.length];
        for (int i = spans.size() - 1; i >= 0; i--) {
            int block = spans.get(i).block();
            long total = 0;
            if (allowed.test(block)) {
                if (isEnd.test(block)) {
                    total = 1;
                } else {
                    for (int successor : forwardSuccessors(block)) {
                        if (firstRows[successor] >= 0) {
                            total = saturatingAdd(total, counts[successor]);
                        }
                    }
                }
            }
            counts[block] = total;
        }
        return counts[entry];
    }

    // The path through `allowed` blocks to an `isEnd` block with most samples: its blocks
    // into `blocks`, returning how many.
    private int hottestPath(java.util.function.IntPredicate allowed, java.util.function.IntPredicate isEnd,
            int[] blocks) {
        // By block: the samples of the hottest way from it to an end (if reached, whether
        // any), and its next block on that way (-1 for none).
        long[] best = new long[firstRows.length];
        boolean[] reaches = new boolean[firstRows.length];
        int[] next = new int[firstRows.length];
        Arrays.fill(next, -1);
        for (int i = spans.size() - 1; i >= 0; i--) {
            int block = spans.get(i).block();
            if (!allowed.test(block)) {
                continue;
            }
            if (isEnd.test(block)) {
                best[block] = blockSamples(block);
                reaches[block] = true;
                continue;
            }
            for (int successor : forwardSuccessors(block)) {
                if (firstRows[successor] >= 0 && reaches[successor]
                        && (next[block] < 0 || best[successor] > best[next[block]])) {
                    next[block] = successor;
                }
            }
            if (next[block] >= 0) {
                best[block] = blockSamples(block) + best[next[block]];
                reaches[block] = true;
            }
        }
        int count = 0;
        for (int block = entry; block >= 0; block = next[block]) {
            blocks[count++] = block;
        }
        return count;
    }

    // Whether a path is one iteration of the region's loop: it ends with a back-edge to its start.
    private boolean iterates(int[] path) {
        if (loop < 0) {
            return false;
        }
        int last = path[path.length - 1];
        for (BackEdge edge : backEdges) {
            if (edge.fromRow() == last && edge.toRow() == path[0]) {
                return true;
            }
        }
        return false;
    }

    // Iterations simulated to measure a loop's steady state: as many as fit in
    // SIMULATED_ROWS rows, within these bounds.
    private static final int MINIMUM_ITERATIONS = 4;
    private static final int MAXIMUM_ITERATIONS = 32;
    private static final int SIMULATED_ROWS = 8192;

    /**
     * The cycles a path takes per pass when passes follow one another, as a loop's
     * iterations do: the path's instructions are scheduled {@code iterations} times in a row
     * by the chart's model (in-order dispatch at the core's width, each kind's throughput,
     * registers ready when their writer's bar ends), with the registers an iteration writes
     * read by the next, so iterations overlap as far as their dependencies, the dispatch
     * width and the units allow. Control flow latency is hidden: a branch holds nothing up
     * (no instruction waits for one, as if predicted correctly), and the loop control isn't
     * moved after the rest of the iteration as in the chart. The result is the rate at which
     * iterations complete (the latest bar end of each, never decreasing) over the second
     * half of them, past the start-up; with one iteration (a region that isn't a loop) it is
     * the cycle the pass's last bar ends in, at least 1.
     */
    private double steadyCycles(int[] path, int iterations, boolean indexed) {
        IssueSchedule scratch = new IssueSchedule(this, indexed);
        State state = new State();
        int[] completed = new int[iterations];
        int completion = 1;
        for (int iteration = 0; iteration < iterations; iteration++) {
            for (int r : path) {
                Row row = rows.get(r);
                scratch.schedule(row.instruction(), row.block(), state, false, NONE);
                completion = Math.max(completion, scratch.rows.get(scratch.rows.size() - 1).end());
            }
            completed[iteration] = completion;
        }
        if (iterations == 1) {
            return completion;
        }
        int half = iterations / 2;
        double rate = (double) (completed[iterations - 1] - completed[half - 1]) / (iterations - half);
        // An iteration can't complete faster than its micro-ops dispatch (the measurement's
        // whole cycles can make the rate look a little faster).
        int microOps = 0;
        for (int r : path) {
            microOps += Math.max(1, rows.get(r).cost().map(InstructionCosts.Cost::microOps).orElse(1));
        }
        return Math.max(rate, (double) microOps / Math.max(1, costs.dispatchWidth()));
    }

    /** The region's blocks. */
    public BitSet region() {
        return (BitSet) region.clone();
    }

    /** The rows, one per instruction of each scheduled block, block by block. */
    public List<Row> rows() {
        return rows;
    }

    public List<BlockSpan> blockSpans() {
        return spans;
    }

    /** Every arm of every fork; arms within an arm come before it. */
    public List<Arm> arms() {
        return arms;
    }

    public List<BackEdge> backEdges() {
        return backEdges;
    }

    /** Control flow between scheduled blocks, along forward edges, by row. */
    public List<Link> links() {
        return links;
    }

    /** Whether the walk stopped at {@link #MAXIMUM_ROWS}. */
    public boolean truncated() {
        return truncated;
    }

    /** The costs the schedule was made with. */
    public InstructionCosts costs() {
        return costs;
    }

    /** The paths through the region, saturating at {@code Long.MAX_VALUE}. */
    public long paths() {
        return controlFlow.blocks().isEmpty() ? 0 : paths[entry];
    }
}
