package instructive.analyse;

import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import instructive.disassemble.RegisterModel;
import instructive.disassemble.RegisterUsage;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Data dependencies between a method's instructions, following its control flow.
 *
 * <p>An instruction depends on every instruction whose write to a register it reads can
 * reach it along some path through the {@link ControlFlowGraph}: its reaching
 * definitions. Following dependencies back gives chains of instructions that must
 * complete one after another.
 *
 * <p>Dependencies come in two kinds. Reaching definitions are computed twice, once on
 * the whole graph and once without its retreating edges (loop back-edges). A write that
 * reaches an instruction only around a back-edge is <em>loop-carried</em>: the
 * instruction uses a value computed on a previous iteration. The rest are within one
 * pass through the code.
 *
 * <ul>
 *   <li><b>Straight-line chains</b> ({@link #chainLength(int)}) follow within-iteration
 *       dependencies between instructions in the same innermost loop (or both outside any
 *       loop), so a chain describes one iteration and doesn't run in from code before the
 *       loop or out into code after it.</li>
 *   <li><b>Recurrences</b> ({@link #recurrences()}) are cycles closed by a loop-carried
 *       dependency: the longest within-iteration path from the instruction using the
 *       carried value back to the instruction producing it, inside their loop. A
 *       recurrence's length is how many dependent instructions every iteration must run
 *       in sequence, however many iterations the loop is unrolled into.</li>
 * </ul>
 *
 * <p>An instruction whose register usage is unknown (one that couldn't be decoded) may
 * have written any register, so no definition reaches past it.
 *
 * <p>Built {@linkplain #of(ControlFlowGraph, RegisterModel, MemoryLocations, boolean) with
 * memory}, a store and a load of the same {@link MemoryLocations location} are a
 * dependency too: a value carried round a loop through memory (a field updated across a
 * call, {@code hist[x]++}) closes a recurrence like one carried in a register, with
 * store forwarding on its cycle. These dependencies are kept apart from register ones
 * ({@link #memoryDependencies} and {@link #loopCarriedMemoryDependencies}).
 * {@link #dependencies} and {@link #loopCarriedDependencies}
 * are registers' alone, while recurrences follow both. Frame slots (spills) are never
 * locations here: no dependency, chain or recurrence is traced from a spill to its reload,
 * except by the chains along taken paths ({@link #chainsWithin}), when no call comes between.
 */
public final class DependencyGraph {

    /**
     * A cycle of dependent instructions closed by a loop-carried dependency.
     *
     * @param loop     the index of the loop in {@link ControlFlowGraph#loops()}
     * @param register the register carrying the value from one iteration to the next
     * @param cycle    instruction indexes, from the one using the carried value to the one
     *                 producing it
     */
    public record Recurrence(int loop, String register, List<Integer> cycle, Carrier carrier) {
        public Recurrence {
            cycle = List.copyOf(cycle);
        }

        /** A recurrence carried in {@code register}. */
        public Recurrence(int loop, String register, List<Integer> cycle) {
            this(loop, register, cycle, Carrier.REGISTER);
        }

        public int length() {
            return cycle.size();
        }
    }

    /** What carries a recurrence's value from one iteration to the next. */
    public enum Carrier {
        /** A register, named by {@link Recurrence#register()}. */
        REGISTER,
        /**
         * Memory: a store, then a load of the same location on the next iteration, whose
         * address {@link Recurrence#register()} gives. Every iteration's load waits for the
         * last one's store.
         */
        MEMORY,
        /**
         * Memory at an address indexed by a value the loop changes ({@code hist[x]++}), or a
         * cycle through such accesses: a recurrence only when the indexes repeat.
         */
        INDEXED_MEMORY,
    }

    // Dependencies carried round a back-edge: each instruction's writers, in the order of the
    // names (registers and locations) they're carried in, and those names, by position.
    private static final class Carried {
        final Relation writers;
        final String[] names;

        Carried(Relation writers, String[] names) {
            this.writers = writers;
            this.names = names;
        }
    }

    // Builds a Carried row by row.
    private static final class CarriedBuilder {
        final Relation.Builder writers;
        String[] names = new String[16];

        CarriedBuilder(int size, Scratch scratch) {
            writers = new Relation.Builder(size, scratch);
        }

        void add(int writer, String name) {
            int k = writers.position();
            if (k == names.length) {
                names = Arrays.copyOf(names, k * 2);
            }
            names[k] = name;
            writers.add(writer);
        }

        // Adds the writers of a read of `name` that reach only round a retreating edge: in
        // row q of `all` but not of `forward` (a part of it), in `all`'s order.
        void addCarried(Relation forward, Relation all, int q, String name) {
            int a = all.start(q);
            int aEnd = all.end(q);
            int f = forward.start(q);
            int fEnd = forward.end(q);
            if (aEnd - a == fEnd - f) {
                return;
            }
            for (; a < aEnd; a++) {
                int definition = all.value(a);
                while (f < fEnd && forward.value(f) < definition) {
                    f++;
                }
                if (f < fEnd && forward.value(f) == definition) {
                    continue;
                }
                add(definition, name);
            }
        }

        void addRow(Carried carried, int i) {
            for (int k = carried.writers.start(i), e = carried.writers.end(i); k < e; k++) {
                add(carried.writers.value(k), carried.names[k]);
            }
        }

        Carried build() {
            return new Carried(writers.build(), names);
        }
    }

    private final ControlFlowGraph controlFlow;
    private final RegisterUsage[] usage;
    // The registers' reaching definitions, numbering the registers written.
    private final ReachingDefinitions registerDefinitions;
    // Each instruction's within-iteration writers, ascending.
    private final Relation dependencies;
    // Each instruction's within-iteration memory writers, exact and indexed locations.
    private final Relation memoryDependencies;
    private final Relation indexedDependencies;
    private final MemoryLocations memory;
    // The within-iteration writers of the registers each instruction stores to memory.
    private final Relation storedDependencies;
    private final Carried carried;
    // Each instruction's loop-carried register writers, distinct and sorted.
    private final Relation carriedWriters;
    private final Relation[] allWriters;
    // Instruction indexes in topological order for within-iteration dependencies:
    // blocks in reverse postorder, instructions in order within each.
    private final int[] order;
    private final int[] positionOf;
    private final int[] chainLength;
    private final int[] longest;
    private final boolean[] extended;
    // Found on first use: the indexed graph's are never needed whole (indexedRecurrences()).
    private volatile List<Recurrence> recurrences;
    // Row i: the instructions whose within-iteration dependencies include i, ascending;
    // built on first use.
    private volatile Relation users;

    /**
     * Reaching definitions of the registers alone: the same in every graph of a method,
     * with memory or without, so solved once and shared ({@link MethodGraphs} keeps one).
     */
    static final class RegisterFlow {
        final ControlFlowGraph controlFlow;
        final RegisterUsage[] usage;
        // Each instruction's registers read, sorted, as the solution indexes them.
        final String[][] reads;
        // Each instruction's registers by number.
        final RegisterNumbers.Numbered[] numbered;
        final ReachingDefinitions definitions;
        // Where this method's graphs solve, the memory graphs built on this flow included.
        final Scratch scratch;

        RegisterFlow(ControlFlowGraph controlFlow, RegisterModel registers) {
            this(controlFlow, registers, new Scratch());
        }

        RegisterFlow(ControlFlowGraph controlFlow, RegisterModel registers, Scratch scratch) {
            this.controlFlow = controlFlow;
            this.scratch = scratch;
            CachingRegisterModel caching = CachingRegisterModel.forCode(registers, controlFlow);
            int size = controlFlow.instructions().size();
            usage = new RegisterUsage[size];
            reads = new String[size][];
            numbered = new RegisterNumbers.Numbered[size];
            int[][] readIds = new int[size][];
            int[][] writtenIds = new int[size][];
            boolean[] known = new boolean[size];
            for (int i = 0; i < size; i++) {
                usage[i] = caching.usage(i);
                RegisterNumbers.Numbered n = caching.numbered(i);
                numbered[i] = n;
                reads[i] = n.sortedReadNames();
                readIds[i] = n.sortedReads();
                // The stack pointer carries no value from one instruction to another. Compiled Java code
                // sets it in the prologue and every push around a call has its pop (stp x0, x14,
                // [sp, #-0x10]! ... ldp x0, x14, [sp], #0x10; push/pop, call/ret on x86), so it is the
                // same at every instruction of the body: the frame's base, not a value the code
                // computes. Written by a push, it would make what's loaded from the stack after it depend
                // on the registers pushed, and close cycles through sp round every loop with a slow-path
                // call: 78% of the recurrences of a javac recording, none of them real.
                writtenIds[i] = n.writesWithoutStackPointer();
                known[i] = usage[i].known();
            }
            RegisterNumbers numbers = caching.numbers();
            definitions = new ReachingDefinitions(controlFlow, known, readIds, writtenIds, numbers.size(), scratch,
                    numbers::find);
        }
    }

    // The graph with memory if memory isn't null, else the register graph.
    private static DependencyGraph build(ControlFlowGraph controlFlow, RegisterFlow registerFlow, MemoryLocations memory,
            boolean indexed) {
        DependencyGraph registers = new DependencyGraph(controlFlow, registerFlow);
        return memory == null ? registers : new DependencyGraph(registers, registerFlow, memory, indexed);
    }

    // The register graph: dependencies through registers alone.
    private DependencyGraph(ControlFlowGraph controlFlow, RegisterFlow registerFlow) {
        if (registerFlow.controlFlow != controlFlow) {
            throw new IllegalArgumentException("register flow of another control flow graph");
        }
        this.controlFlow = controlFlow;
        this.memory = null;
        this.registerDefinitions = registerFlow.definitions;
        int size = controlFlow.instructions().size();
        RegisterUsage[] usage = registerFlow.usage;
        this.usage = usage;
        String[][] sortedReads = registerFlow.reads;
        ReachingDefinitions definitions = registerFlow.definitions;
        Relation forward = definitions.forward();
        Relation all = definitions.all();
        // Each row the union of the reads' writers (ascending, so sorting a row merges).
        Scratch scratch = registerFlow.scratch;
        Relation.Builder within = new Relation.Builder(size, scratch);
        Relation.Builder stored = new Relation.Builder(size, scratch);
        CarriedBuilder carriedHere = new CarriedBuilder(size, scratch);
        for (int i = 0; i < size; i++) {
            String[] reads = sortedReads[i];
            RegisterNumbers.Numbered numbered = registerFlow.numbered[i];
            int[] readNumbers = numbered.sortedReads();
            boolean stores = numbered.stored().length > 0;
            for (int r = 0; r < reads.length; r++) {
                int q = definitions.slot(i, r);
                boolean isStored = stores && numbered.stores(readNumbers[r]);
                for (int k = forward.start(q), e = forward.end(q); k < e; k++) {
                    within.add(forward.value(k));
                    if (isStored) {
                        stored.add(forward.value(k));
                    }
                }
                carriedHere.addCarried(forward, all, q, reads[r]);
            }
            within.sortRow();
            within.endRow();
            stored.sortRow();
            stored.endRow();
            carriedHere.writers.endRow();
        }
        this.dependencies = within.build();
        this.storedDependencies = stored.build();
        this.memoryDependencies = Relation.empty(size);
        this.indexedDependencies = memoryDependencies;
        this.carried = carriedHere.build();
        // The writers of the registers (not memory locations) carried into each instruction.
        Relation.Builder carriedRegisters = new Relation.Builder(size, scratch);
        for (int i = 0; i < size; i++) {
            for (int k = carried.writers.start(i), e = carried.writers.end(i); k < e; k++) {
                if (!MemoryLocations.isLocation(carried.names[k])) {
                    carriedRegisters.add(carried.writers.value(k));
                }
            }
            carriedRegisters.sortRow();
            carriedRegisters.endRow();
        }
        this.carriedWriters = carriedRegisters.build();
        this.allWriters = new Relation[] {dependencies, carriedWriters};

        this.order = new int[size];
        this.positionOf = new int[size];
        int position = 0;
        for (int block : controlFlow.reversePostorder()) {
            ControlFlowGraph.BasicBlock basicBlock = controlFlow.blocks().get(block);
            for (int i = basicBlock.start(); i < basicBlock.end(); i++) {
                order[position] = i;
                positionOf[i] = position++;
            }
        }

        this.chainLength = new int[size];
        this.longest = new int[size];
        this.extended = new boolean[size];
        chains(controlFlow, order, positionOf, dependencies, chainLength, longest, extended);
    }

    /**
     * {@code registers}' graph with dependencies through {@code memory}'s locations added.
     * Everything through registers alone (dependencies, stores' dependencies, carried
     * writers) is the same as {@code registers}', so it is shared, not rebuilt; only the
     * locations' reaching definitions are solved, frame slots left out, so straight-line
     * chains are shared too.
     */
    private DependencyGraph(DependencyGraph registers, RegisterFlow registerFlow, MemoryLocations memory,
            boolean indexed) {
        if (registers.memory != null || registerFlow.controlFlow != registers.controlFlow) {
            throw new IllegalArgumentException("not the register graph of this register flow");
        }
        this.controlFlow = registers.controlFlow;
        this.memory = memory;
        this.usage = registers.usage;
        this.registerDefinitions = registers.registerDefinitions;
        this.dependencies = registers.dependencies;
        this.storedDependencies = registers.storedDependencies;
        this.carriedWriters = registers.carriedWriters;
        this.allWriters = registers.allWriters;
        this.order = registers.order;
        this.positionOf = registers.positionOf;
        int size = order.length;
        String[][] locationReads = new String[size][];
        String[][] locationWrites = new String[size][];
        boolean[] known = new boolean[size];
        for (int i = 0; i < size; i++) {
            locationReads[i] = sortedDistinct(withoutFrame(memory, memory.loads(i, indexed)));
            locationWrites[i] = distinct(withoutFrame(memory, memory.stores(i, indexed)));
            known[i] = usage[i].known();
        }
        ReachingDefinitions locations = ReachingDefinitions.ofNames(controlFlow, known, locationReads, locationWrites,
                registerFlow.scratch, memory);
        Relation locationForward = locations.forward();
        Relation locationAll = locations.all();
        ReachingDefinitions registerDefinitions = registerFlow.definitions;
        Relation.Builder memoryWriters = new Relation.Builder(size, registerFlow.scratch);
        Relation.Builder indexedWriters = new Relation.Builder(size, registerFlow.scratch);
        CarriedBuilder carriedHere = new CarriedBuilder(size, registerFlow.scratch);
        for (int i = 0; i < size; i++) {
            String[] here = locationReads[i];
            if (here.length == 0) {
                memoryWriters.endRow();
                indexedWriters.endRow();
                carriedHere.addRow(registers.carried, i);
                carriedHere.writers.endRow();
                continue;
            }
            for (int b = 0; b < here.length; b++) {
                int q = locations.slot(i, b);
                boolean isIndexed = MemoryLocations.isIndexed(here[b]);
                for (int k = locationForward.start(q), e = locationForward.end(q); k < e; k++) {
                    memoryWriters.add(locationForward.value(k));
                    if (isIndexed) {
                        indexedWriters.add(locationForward.value(k));
                    }
                }
            }
            memoryWriters.sortRow();
            memoryWriters.endRow();
            indexedWriters.sortRow();
            indexedWriters.endRow();
            // Carried dependencies of the registers and locations read, in the order of
            // their names, as one list (no location is a register).
            String[] registerReads = registerFlow.reads[i];
            int a = 0;
            int b = 0;
            while (a < registerReads.length || b < here.length) {
                if (b == here.length || a < registerReads.length && registerReads[a].compareTo(here[b]) < 0) {
                    carriedHere.addCarried(registerDefinitions.forward(), registerDefinitions.all(),
                            registerDefinitions.slot(i, a), registerReads[a]);
                    a++;
                } else {
                    carriedHere.addCarried(locationForward, locationAll, locations.slot(i, b), here[b]);
                    b++;
                }
            }
            carriedHere.writers.endRow();
        }
        this.memoryDependencies = memoryWriters.build();
        this.indexedDependencies = indexedWriters.build();
        this.carried = carriedHere.build();
        this.chainLength = registers.chainLength;
        this.longest = registers.longest;
        this.extended = registers.extended;
    }

    // Each instruction's longest straight-line chain in topological `order`: the chain of its
    // longest writer (through `dependencies`) in its own innermost loop, latest of equals,
    // plus itself.
    private static void chains(ControlFlowGraph controlFlow, int[] order, int[] positionOf, Relation dependencies,
            int[] chainLength, int[] longest, boolean[] extended) {
        for (int i : order) {
            int loop = controlFlow.innermostLoop(controlFlow.blockOf(i));
            int best = longestWriter(controlFlow, loop, dependencies, i, -1, chainLength, positionOf);
            chainLength[i] = best < 0 ? 1 : chainLength[best] + 1;
            longest[i] = best;
        }
        for (int predecessor : longest) {
            if (predecessor >= 0) {
                extended[predecessor] = true;
            }
        }
    }

    // The longest of row i of `writers` in `loop`, or `best` if none is longer.
    private static int longestWriter(ControlFlowGraph controlFlow, int loop, Relation writers, int i, int best,
            int[] chainLength, int[] positionOf) {
        for (int k = writers.start(i), e = writers.end(i); k < e; k++) {
            int dependency = writers.value(k);
            if (controlFlow.innermostLoop(controlFlow.blockOf(dependency)) != loop) {
                continue;
            }
            if (best < 0 || chainLength[dependency] > chainLength[best]
                    || (chainLength[dependency] == chainLength[best] && positionOf[dependency] > positionOf[best])) {
                best = dependency;
            }
        }
        return best;
    }

    private static final String[] NO_LOCATIONS = new String[0];
    private static final int[] NONE = new int[0];

    // `names`' frame slots alone.
    private static String[] onlyFrame(MemoryLocations memory, String[] names) {
        int frames = 0;
        for (String name : names) {
            if (memory.isFrame(name)) {
                frames++;
            }
        }
        if (frames == names.length) {
            return names;
        }
        String[] kept = new String[frames];
        int n = 0;
        for (String name : names) {
            if (memory.isFrame(name)) {
                kept[n++] = name;
            }
        }
        return kept;
    }

    // `names` without frame slots: a spill and its reload are the register allocator's
    // traffic, not the program's, so no dependency is traced through a slot.
    private static String[] withoutFrame(MemoryLocations memory, String[] names) {
        int frames = 0;
        for (String name : names) {
            if (memory.isFrame(name)) {
                frames++;
            }
        }
        if (frames == 0) {
            return names;
        }
        String[] kept = new String[names.length - frames];
        int n = 0;
        for (String name : names) {
            if (!memory.isFrame(name)) {
                kept[n++] = name;
            }
        }
        return kept;
    }

    // The distinct names, sorted: the array itself if it is already (most have one name).
    private static String[] sortedDistinct(String[] names) {
        if (names.length == 0) {
            return NO_LOCATIONS;
        }
        boolean sorted = true;
        for (int k = 1; k < names.length && sorted; k++) {
            sorted = names[k - 1].compareTo(names[k]) < 0;
        }
        if (sorted) {
            return names;
        }
        String[] all = names.clone();
        Arrays.sort(all);
        int distinct = 0;
        for (int k = 0; k < all.length; k++) {
            if (distinct == 0 || !all[k].equals(all[distinct - 1])) {
                all[distinct++] = all[k];
            }
        }
        return distinct == all.length ? all : Arrays.copyOf(all, distinct);
    }

    // The distinct names, in order of first appearance (a handful: a linear scan): the array
    // itself if they are distinct already.
    private static String[] distinct(String[] names) {
        if (names.length == 0) {
            return NO_LOCATIONS;
        }
        String[] all = null;
        int n = 0;
        for (int k = 0; k < names.length; k++) {
            boolean repeated = false;
            for (int j = 0; j < k && !repeated; j++) {
                repeated = names[j].equals(names[k]);
            }
            if (repeated && all == null) {
                // The distinct ones so far are names[0..k): keep them, room for the rest.
                all = Arrays.copyOf(names, names.length);
                n = k;
            } else if (!repeated && all != null) {
                n = addIfAbsent(all, n, names[k]);
            }
        }
        return all == null ? names : Arrays.copyOf(all, n);
    }

    private static int addIfAbsent(String[] into, int n, String value) {
        for (int k = 0; k < n; k++) {
            if (into[k].equals(value)) {
                return n;
            }
        }
        into[n] = value;
        return n + 1;
    }

    /** Builds the graph for {@code instructions}, which must be in address order. */
    public static DependencyGraph of(List<Instruction> instructions, RegisterModel registers) {
        ControlFlowGraph controlFlow = ControlFlowGraph.of(instructions);
        return new DependencyGraph(controlFlow, new RegisterFlow(controlFlow, registers));
    }

    /** Builds the graph for the instructions of {@code controlFlow}. */
    public static DependencyGraph of(ControlFlowGraph controlFlow, RegisterModel registers) {
        return new DependencyGraph(controlFlow, new RegisterFlow(controlFlow, registers));
    }

    /**
     * Builds the graph for the instructions of {@code controlFlow} with dependencies through
     * {@code memory}'s exact locations and, if {@code indexed}, its indexed ones too: as if
     * every indexed access met the last one of its location, as it does when the indexes all
     * repeat.
     */
    public static DependencyGraph of(ControlFlowGraph controlFlow, RegisterModel registers, MemoryLocations memory,
            boolean indexed) {
        return build(controlFlow, new RegisterFlow(controlFlow, registers), memory, indexed);
    }

    /** The register graph, reusing a method's register solution. */
    static DependencyGraph of(ControlFlowGraph controlFlow, RegisterFlow registers) {
        return new DependencyGraph(controlFlow, registers);
    }

    /**
     * {@code registers}' graph (the register graph of {@code flow}) with dependencies through
     * {@code memory}, sharing everything through registers alone.
     */
    static DependencyGraph withMemory(DependencyGraph registers, RegisterFlow flow, MemoryLocations memory,
            boolean indexed) {
        return new DependencyGraph(registers, flow, memory, indexed);
    }

    // The smallest loop containing blocks a and b (the first of equals), or -1, given each
    // block's loops smallest first.
    private int commonLoop(int[][] loopsOfBlock, int a, int b) {
        List<ControlFlowGraph.Loop> loops = controlFlow.loops();
        for (int loop : loopsOfBlock[a]) {
            if (loops.get(loop).contains(b)) {
                return loop;
            }
        }
        return -1;
    }

    // Each block's loops, smallest first, equals in loop order.
    private int[][] loopsOfBlocks() {
        List<ControlFlowGraph.Loop> loops = controlFlow.loops();
        int blocks = controlFlow.blocks().size();
        // Loops by size, equals in loop order, so each block's list comes out sorted: sorted
        // as size << 32 | loop, then unpacked.
        long[] keys = new long[loops.size()];
        for (int loop = 0; loop < keys.length; loop++) {
            keys[loop] = (long) loops.get(loop).size() << 32 | loop;
        }
        Arrays.sort(keys);
        int[] bySize = new int[keys.length];
        for (int i = 0; i < keys.length; i++) {
            bySize[i] = (int) keys[i];
        }
        int[] counts = new int[blocks];
        for (ControlFlowGraph.Loop loop : loops) {
            BitSet members = loop.blocks();
            for (int block = members.nextSetBit(0); block >= 0; block = members.nextSetBit(block + 1)) {
                counts[block]++;
            }
        }
        int[][] result = new int[blocks][];
        for (int block = 0; block < blocks; block++) {
            result[block] = counts[block] == 0 ? NONE : new int[counts[block]];
            counts[block] = 0;
        }
        for (int loop : bySize) {
            BitSet members = loops.get(loop).blocks();
            for (int block = members.nextSetBit(0); block >= 0; block = members.nextSetBit(block + 1)) {
                result[block][counts[block]++] = loop;
            }
        }
        return result;
    }

    // Every recurrence, or with onlyIndexed only those carried through indexed memory: then
    // only dependencies carried through locations are followed (a register's recurrence is
    // carried in the register). Leaving the others out changes no distance: a scan covers
    // the positions up to the furthest writer it is for, and distances there depend only on
    // what comes before them.
    private List<Recurrence> findRecurrences(boolean onlyIndexed) {
        List<Recurrence> found = new ArrayList<>();
        int size = order.length;
        // Each loop's last instruction in reverse postorder: no path inside the loop goes past it.
        List<ControlFlowGraph.Loop> loops = controlFlow.loops();
        int[] lastPosition = new int[loops.size()];
        Arrays.fill(lastPosition, -1);
        for (int p = 0; p < size; p++) {
            int block = controlFlow.blockOf(order[p]);
            for (int loop = 0; loop < loops.size(); loop++) {
                if (loops.get(loop).contains(block)) {
                    lastPosition[loop] = p;
                }
            }
        }
        // Longest within-iteration path from a user, inside a loop. Reused between
        // dependencies: only the scanned range is reset, and a dependency with the same
        // user and loop as the last one reuses its distances.
        int[] distance = new int[size];
        int[] parent = new int[size];
        // Whether the longest path to an instruction takes an indexed memory dependency.
        boolean[] viaIndexed = new boolean[size];
        int scannedUser = -1;
        int scannedLoop = -1;
        // The last position scanned: no path to a writer goes past the writer's position, as
        // reverse postorder orders forward edges, so a scan stops at the user's furthest
        // writer in the loop.
        int scannedLimit = -1;
        int[][] loopsOfBlock = loopsOfBlocks();
        // The user's carried dependencies (with onlyIndexed, those through locations): the
        // positions of their writers and names in `carried`.
        int[] fromUser = new int[8];
        int[] loopOf = new int[8];
        for (int user = 0; user < size; user++) {
            int count = 0;
            for (int k = carried.writers.start(user), e = carried.writers.end(user); k < e; k++) {
                if (onlyIndexed && !MemoryLocations.isLocation(carried.names[k])) {
                    continue;
                }
                if (count == fromUser.length) {
                    fromUser = Arrays.copyOf(fromUser, count * 2);
                    loopOf = Arrays.copyOf(loopOf, count * 2);
                }
                fromUser[count++] = k;
            }
            if (count == 0) {
                continue;
            }
            for (int k = 0; k < count; k++) {
                loopOf[k] = commonLoop(loopsOfBlock, controlFlow.blockOf(user),
                        controlFlow.blockOf(carried.writers.value(fromUser[k])));
            }
            for (int k = 0; k < count; k++) {
                int dependencyWriter = carried.writers.value(fromUser[k]);
                String dependencyName = carried.names[fromUser[k]];
                int loop = loopOf[k];
                if (loop < 0) {
                    continue;
                }
                if (user != scannedUser || loop != scannedLoop) {
                    if (scannedUser >= 0) {
                        distance[scannedUser] = 0;
                        for (int p = positionOf[scannedUser] + 1; p <= scannedLimit; p++) {
                            distance[order[p]] = 0;
                        }
                    }
                    int limit = -1;
                    for (int j = 0; j < count; j++) {
                        if (loopOf[j] == loop) {
                            limit = Math.max(limit, positionOf[carried.writers.value(fromUser[j])]);
                        }
                    }
                    limit = Math.min(limit, lastPosition[loop]);
                    scannedUser = user;
                    scannedLoop = loop;
                    scannedLimit = limit;
                    ControlFlowGraph.Loop body = loops.get(loop);
                    distance[user] = 1;
                    parent[user] = -1;
                    viaIndexed[user] = false;
                    for (int p = positionOf[user] + 1; p <= limit; p++) {
                        int i = order[p];
                        if (!body.contains(controlFlow.blockOf(i))) {
                            continue;
                        }
                        for (int q = dependencies.start(i), e = dependencies.end(i); q < e; q++) {
                            int previous = dependencies.value(q);
                            if (distance[previous] > 0 && distance[previous] + 1 > distance[i]) {
                                distance[i] = distance[previous] + 1;
                                parent[i] = previous;
                                viaIndexed[i] = viaIndexed[previous];
                            }
                        }
                        for (int q = memoryDependencies.start(i), e = memoryDependencies.end(i); q < e; q++) {
                            int previous = memoryDependencies.value(q);
                            if (distance[previous] > 0 && distance[previous] + 1 > distance[i]) {
                                distance[i] = distance[previous] + 1;
                                parent[i] = previous;
                                viaIndexed[i] = viaIndexed[previous] || indexedDependencies.contains(i, previous);
                            }
                        }
                    }
                }
                if (distance[dependencyWriter] == 0) {
                    continue;
                }
                List<Integer> cycle = new ArrayList<>();
                for (int i = dependencyWriter; i >= 0; i = parent[i]) {
                    cycle.add(i);
                }
                Collections.reverse(cycle);
                String carrier = dependencyName;
                if (!MemoryLocations.isLocation(carrier)) {
                    // Carried in a register, whatever the path: one through indexed accesses
                    // isn't certain, but its carrier is the register.
                    found.add(new Recurrence(loop, carrier, cycle, Carrier.REGISTER));
                } else {
                    Carrier kind = MemoryLocations.isIndexed(carrier) || viaIndexed[dependencyWriter]
                            ? Carrier.INDEXED_MEMORY : Carrier.MEMORY;
                    if (!onlyIndexed || kind == Carrier.INDEXED_MEMORY) {
                        found.add(new Recurrence(loop, memory.text(carrier), cycle, kind));
                    }
                }
            }
        }
        return List.copyOf(found);
    }

    public ControlFlowGraph controlFlow() {
        return controlFlow;
    }

    public int size() {
        return order.length;
    }

    public Instruction instruction(int index) {
        return controlFlow.instructions().get(index);
    }

    /** The registers instruction {@code index} reads and writes, worked out once when the graph was built. */
    RegisterUsage usage(int index) {
        return usage[index];
    }

    /** The writers whose values reach instruction {@code index} within one pass through the code. */
    public int[] dependencies(int index) {
        return dependencies.row(index);
    }

    /**
     * The instructions that depend on each instruction within one pass through the code:
     * the inverse of {@link #dependencies}, each row ascending.
     */
    Relation users() {
        Relation all = users;
        if (all == null) {
            all = dependencies.inverse(dependencies.size());
            users = all;
        }
        return all;
    }

    /**
     * The stores whose values instruction {@code index} loads within one pass through the
     * code: empty unless the graph was built with memory.
     */
    public int[] memoryDependencies(int index) {
        return memoryDependencies.row(index);
    }

    /**
     * The register the location a memory recurrence is carried through is addressed from;
     * empty for a register's recurrence, or a location
     * addressed from a loaded pointer.
     */
    public Optional<String> carrierRoot(Recurrence recurrence) {
        if (memory == null || recurrence.carrier() == Carrier.REGISTER) {
            return Optional.empty();
        }
        int user = recurrence.cycle().get(0);
        int writer = recurrence.cycle().get(recurrence.length() - 1);
        for (int k = carried.writers.start(user), e = carried.writers.end(user); k < e; k++) {
            if (carried.writers.value(k) == writer && MemoryLocations.isLocation(carried.names[k])) {
                return memory.root(carried.names[k]);
            }
        }
        return Optional.empty();
    }

    /** The stores reaching this load only across a retreating edge, empty for a register-only graph. */
    public int[] loopCarriedMemoryDependencies(int index) {
        int[] writers = new int[carried.writers.end(index) - carried.writers.start(index)];
        int n = 0;
        for (int k = carried.writers.start(index), e = carried.writers.end(index); k < e; k++) {
            if (MemoryLocations.isLocation(carried.names[k])) {
                writers[n++] = carried.writers.value(k);
            }
        }
        Arrays.sort(writers, 0, n);
        int distinct = 0;
        for (int k = 0; k < n; k++) {
            if (distinct == 0 || writers[k] != writers[distinct - 1]) {
                writers[distinct++] = writers[k];
            }
        }
        return distinct == 0 ? NONE : Arrays.copyOf(writers, distinct);
    }

    /** The writers whose values reach instruction {@code index} only from a previous loop iteration. */
    public int[] loopCarriedDependencies(int index) {
        return carriedWriters.row(index);
    }

    /** {@link #dependencies} of every instruction, without copying: row {@code i} is instruction {@code i}'s. */
    Relation writers() {
        return dependencies;
    }

    /** {@link #loopCarriedDependencies} of every instruction, without copying. */
    Relation carriedWriters() {
        return carriedWriters;
    }

    /** {@link #writers()} and {@link #carriedWriters()}, in that order: every writer reaching an instruction. */
    Relation[] allWriters() {
        return allWriters;
    }

    /**
     * The instructions in {@code body} writing {@code register} whose values reach {@code
     * user}, within an iteration or round a loop, ascending: the union of {@link #writers()}
     * and {@link #carriedWriters()} rows, both sorted, merged without a set.
     */
    int[] writersIn(int user, String register, BitSet body) {
        // Whether a writer writes the register: by number (a writer's usage is known, and
        // every register a known instruction writes is numbered).
        int id = registerDefinitions.nameId(register);
        if (id < 0) {
            return NONE;
        }
        int a = dependencies.start(user);
        int aEnd = dependencies.end(user);
        int b = carriedWriters.start(user);
        int bEnd = carriedWriters.end(user);
        int[] writers = null;
        int count = 0;
        while (a < aEnd || b < bEnd) {
            int writer;
            if (b == bEnd || a < aEnd && dependencies.value(a) < carriedWriters.value(b)) {
                writer = dependencies.value(a++);
            } else if (a == aEnd || carriedWriters.value(b) < dependencies.value(a)) {
                writer = carriedWriters.value(b++);
            } else {
                writer = dependencies.value(a++);
                b++;
            }
            if (body.get(writer) && registerDefinitions.writes(writer, id)) {
                if (writers == null) {
                    writers = new int[aEnd - a + bEnd - b + 1 + count];
                }
                writers[count++] = writer;
            }
        }
        return writers == null ? NONE : count == writers.length ? writers : Arrays.copyOf(writers, count);
    }

    /**
     * Straight-line chains as {@link #chainLength} has them, along paths through
     * {@code blocks} alone: an instruction depends on a write only if the write reaches it
     * without leaving {@code blocks}, and instructions outside are on no chain.
     * {@link TakenPaths} gives the blocks the samples show are run.
     *
     * <p>In a graph {@linkplain #of(ControlFlowGraph, RegisterModel, MemoryLocations, boolean)
     * with memory}, these chains also follow a value from its spill to a reload of its frame
     * slot, if no call comes between: a value spilled for want of registers is still on the
     * chain, and its reload waits for the store to be forwarded. A call ends what the frame
     * carries (the call saves a value kept across it, and no chain of dependent instructions
     * runs through a call), as does a change of the frame (a push or pop moving the stack
     * pointer). {@link #dependencies} and recurrences follow no spill.
     */
    StraightLineChains chainsWithin(BitSet blocks) {
        Relation forward = registerDefinitions.forwardWithin(blocks);
        int size = order.length;
        Relation frameForward = null;
        ReachingDefinitions frames = null;
        if (memory != null) {
            String[][] slotReads = new String[size][];
            String[][] slotWrites = new String[size][];
            boolean[] known = new boolean[size];
            boolean reloads = false;
            for (int i = 0; i < size; i++) {
                slotReads[i] = sortedDistinct(onlyFrame(memory, memory.loads(i, false)));
                slotWrites[i] = distinct(onlyFrame(memory, memory.stores(i, false)));
                // A call ends what the frame carries: taken as of unknown usage here, it kills
                // every slot's definitions and defines none.
                InstructionKind kind = controlFlow.instructions().get(i).kind();
                known[i] = usage[i].known() && kind != InstructionKind.CALL && kind != InstructionKind.INDIRECT_CALL;
                reloads |= slotReads[i].length > 0;
            }
            if (reloads) {
                frames = ReachingDefinitions.ofNames(controlFlow, known, slotReads, slotWrites,
                        registerDefinitions.scratch(), memory);
                frameForward = frames.forwardWithin(blocks);
            }
        }
        Relation.Builder within = new Relation.Builder(size, registerDefinitions.scratch());
        for (int i = 0; i < size; i++) {
            if (blocks.get(controlFlow.blockOf(i))) {
                addWriters(within, registerDefinitions, forward, i);
                if (frames != null) {
                    addWriters(within, frames, frameForward, i);
                }
                within.sortRow();
            }
            within.endRow();
        }
        Relation dependencies = within.build();
        int[] lengths = new int[size];
        int[] longestWriter = new int[size];
        boolean[] extendedBy = new boolean[size];
        chains(controlFlow, order, positionOf, dependencies, lengths, longestWriter, extendedBy);
        for (int i = 0; i < size; i++) {
            if (!blocks.get(controlFlow.blockOf(i))) {
                lengths[i] = 0;
            }
        }
        return new StraightLineChains(lengths, longestWriter, extendedBy);
    }

    /**
     * Each instruction's writers of the registers it reads, along paths through
     * {@code blocks} alone (as {@link #chainsWithin} has them, registers only): a write
     * reaching the read only by way of a block outside isn't one. Within one pass through
     * the code, or with {@code roundLoops} round retreating edges too, from one iteration
     * into the next. Rows of instructions outside {@code blocks} are empty.
     */
    Relation takenDependencies(BitSet blocks, boolean roundLoops) {
        Relation forward = roundLoops ? registerDefinitions.allWithin(blocks) : registerDefinitions.forwardWithin(blocks);
        Relation.Builder within = new Relation.Builder(order.length, registerDefinitions.scratch());
        for (int i = 0; i < order.length; i++) {
            if (blocks.get(controlFlow.blockOf(i))) {
                addWriters(within, registerDefinitions, forward, i);
                within.sortRow();
            }
            within.endRow();
        }
        return within.build();
    }

    // Adds the writers `solved` gives each of instruction i's reads in `definitions` to the row.
    private static void addWriters(Relation.Builder row, ReachingDefinitions definitions, Relation solved, int i) {
        for (int r = 0, n = definitions.readCount(i); r < n; r++) {
            int q = definitions.slot(i, r);
            for (int k = solved.start(q), e = solved.end(q); k < e; k++) {
                row.add(solved.value(k));
            }
        }
    }

    /** The bit sets and buffers this graph's solves use, for solving more in the same. */
    Scratch scratch() {
        return registerDefinitions.scratch();
    }

    /**
     * Each instruction's longest straight-line chain, in some part of the code
     * ({@link #chainsWithin}): its length (0 for an instruction outside that part), its
     * previous instruction, and whether a later chain runs through it.
     */
    static final class StraightLineChains {
        private final int[] length;
        private final int[] longest;
        private final boolean[] extended;

        private StraightLineChains(int[] length, int[] longest, boolean[] extended) {
            this.length = length;
            this.longest = longest;
            this.extended = extended;
        }

        /** The length, in instructions, of the longest chain ending at {@code index}. */
        int length(int index) {
            return length[index];
        }

        /** Whether some later instruction's longest chain runs through {@code index}. */
        boolean isExtended(int index) {
            return extended[index];
        }

        /** The indexes on the longest chain ending at {@code index}, first to last. */
        int[] chain(int index) {
            int[] chain = new int[length[index]];
            int n = chain.length;
            for (int i = index; i >= 0 && n > 0; i = longest[i]) {
                chain[--n] = i;
            }
            return chain;
        }
    }

    /** The length, in instructions, of the longest straight-line chain ending at {@code index}. */
    public int chainLength(int index) {
        return chainLength[index];
    }

    /** Whether some later instruction's longest straight-line chain runs through {@code index}. */
    boolean isExtended(int index) {
        return extended[index];
    }

    /** As {@link #longestChainEndingAt}, unboxed. */
    int[] longestChainArray(int index) {
        int[] chain = new int[chainLength[index]];
        int n = chain.length;
        for (int i = index; i >= 0; i = longest[i]) {
            chain[--n] = i;
        }
        return chain;
    }

    /** The indexes on the longest straight-line chain ending at {@code index}, first to last. */
    public List<Integer> longestChainEndingAt(int index) {
        List<Integer> chain = new ArrayList<>(chainLength[index]);
        for (int i = index; i >= 0; i = longest[i]) {
            chain.add(i);
        }
        Collections.reverse(chain);
        return chain;
    }

    /** Every loop-carried cycle, one per loop-carried dependency that closes one. */
    public List<Recurrence> recurrences() {
        List<Recurrence> found = recurrences;
        if (found == null) {
            found = findRecurrences(false);
            recurrences = found;
        }
        return found;
    }

    /**
     * The {@link Carrier#INDEXED_MEMORY} recurrences of {@link #recurrences()}, in the same
     * order, found without the rest: only dependencies carried through memory can close
     * one.
     */
    List<Recurrence> indexedRecurrences() {
        List<Recurrence> found = recurrences;
        if (found != null) {
            return found.stream().filter(r -> r.carrier() == Carrier.INDEXED_MEMORY).toList();
        }
        return findRecurrences(true);
    }

    /**
     * Everything instruction {@code index}'s result depends on within one iteration of
     * {@code loop}: starting from {@code index}, follow the writers of every register each
     * instruction reads, through loads and address arithmetic as well as the arithmetic,
     * without leaving the loop or following loop-carried dependencies. In address order,
     * {@code index} included.
     */
    public List<Integer> dependenciesWithin(int index, int loop) {
        ControlFlowGraph.Loop body = controlFlow.loops().get(loop);
        BitSet seen = new BitSet();
        ArrayDeque<Integer> work = new ArrayDeque<>();
        seen.set(index);
        work.push(index);
        while (!work.isEmpty()) {
            int next = work.pop();
            for (Relation writers : new Relation[] {dependencies, memoryDependencies}) {
                for (int k = writers.start(next), e = writers.end(next); k < e; k++) {
                    int writer = writers.value(k);
                    if (!seen.get(writer) && body.contains(controlFlow.blockOf(writer))) {
                        seen.set(writer);
                        work.push(writer);
                    }
                }
            }
        }
        return seen.stream().boxed().toList();
    }

    /**
     * The stores in {@code loop} that write out a value produced by one of {@code chain}'s
     * instructions in the same iteration: those whose stored register, not just an
     * address register, was written by the chain. In address order.
     */
    public List<Integer> storesOf(Collection<Integer> chain, int loop) {
        ControlFlowGraph.Loop body = controlFlow.loops().get(loop);
        BitSet members = new BitSet();
        chain.forEach(members::set);
        List<Integer> stores = new ArrayList<>();
        for (int i = 0; i < size(); i++) {
            if (members.get(i) || !body.contains(controlFlow.blockOf(i))) {
                continue;
            }
            for (int k = storedDependencies.start(i), e = storedDependencies.end(i); k < e; k++) {
                if (members.get(storedDependencies.value(k))) {
                    stores.add(i);
                    break;
                }
            }
        }
        return stores;
    }
}
