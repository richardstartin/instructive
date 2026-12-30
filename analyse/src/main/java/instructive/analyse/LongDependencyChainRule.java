package instructive.analyse;

import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import instructive.disassemble.RegisterModel;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.ToLongFunction;

/**
 * Flags long chains of data-dependent instructions. A long chain serialises execution:
 * however wide the CPU, each instruction must wait for the one before it. In a loop, a
 * chain carried from one iteration to the next (a recurrence) bounds the loop's speed
 * however much it is unrolled. Hashing ({@code h = 31 * h + x}) is the classic example.
 *
 * <p>Builds a control-flow-aware {@link DependencyGraph} and reports:
 * <ul>
 *   <li>loop-carried recurrences whose cycle is at least {@code minimumRecurrenceLength}
 *       instructions, keeping the longest where several overlap. The chain reported is
 *       everything the carried value depends on within an iteration, so the samples on
 *       its loads and address arithmetic count towards it too, and the stores writing
 *       out values it produces;</li>
 *   <li>recurrences carried through memory ({@link MemoryLocations}): a store, then on
 *       the next iteration a load of the same location, with store forwarding on the cycle
 *       (a field updated every iteration across a call). These are reported at any length
 *       of at least {@code minimumMemoryRecurrenceLength}, since the forwarding alone costs
 *       several cycles an iteration; never through a frame slot (a spill, which
 *       {@link RegisterSpillRule} reports, and which the graph doesn't follow), memory addressed from a register the runtime keeps
 *       its own structures in (the thread's TLAB top: {@link AllocationInLoopRule}'s), an
 *       atomic update ({@link FetchInLoopRule}'s), or a value copied unchanged (a field
 *       assigned to itself);
 *       Accesses indexed by a value the loop changes ({@code hist[x]++}) make a recurrence
 *       only when the indexes repeat: those are reported too, marked
 *       {@linkplain DependencyChain.CarriedMemory#indexed() indexed}, unless a certain
 *       recurrence covers them;</li>
 *   <li>maximal straight-line chains (ones no later instruction extends) of at least
 *       {@code minimumChainLength} instructions, through registers only: a chain isn't
 *       traced from a spill to its reload. With samples, chains only run along the paths
 *       they show are taken ({@link TakenPaths}): not into an arm with no samples whose
 *       sibling has them, nor through a write that reaches only that way, since a chain
 *       there describes code that didn't run. A chain entirely in a reported recurrence, such as a
 *       chain from the first element's load into the cycle, is left out.</li>
 * </ul>
 * Findings come hottest first, by {@link DependencyChain#samples()}, then by critical path.
 */
public final class LongDependencyChainRule {

    /** The default minimum length of a straight-line chain to flag. */
    public static final int DEFAULT_MINIMUM_CHAIN_LENGTH = 16;
    /**
     * The default minimum length of a recurrence to flag: lower than for straight-line
     * chains, because a recurrence repeats on every iteration.
     */
    public static final int DEFAULT_MINIMUM_RECURRENCE_LENGTH = 8;
    /**
     * The default minimum length of a recurrence through memory to flag: any, since an x86
     * read-modify-write ({@code inc dword ptr [rdx + 4*r9 + 0x10]}) is a cycle on its own.
     */
    public static final int DEFAULT_MINIMUM_MEMORY_RECURRENCE_LENGTH = 1;

    private final int minimumChainLength;
    private final int minimumRecurrenceLength;
    private final int minimumMemoryRecurrenceLength;
    private final Set<String> runtimeRegisters;

    public LongDependencyChainRule() {
        this(DEFAULT_MINIMUM_CHAIN_LENGTH, DEFAULT_MINIMUM_RECURRENCE_LENGTH);
    }

    /**
     * @param runtimeRegisters registers the runtime keeps its structures in ({@link
     *                         FrameModel#threadRegister()}): recurrences through memory
     *                         addressed from them aren't reported
     */
    public LongDependencyChainRule(Set<String> runtimeRegisters) {
        this(DEFAULT_MINIMUM_CHAIN_LENGTH, DEFAULT_MINIMUM_RECURRENCE_LENGTH, DEFAULT_MINIMUM_MEMORY_RECURRENCE_LENGTH,
                runtimeRegisters);
    }

    public LongDependencyChainRule(int minimumChainLength, int minimumRecurrenceLength) {
        this(minimumChainLength, minimumRecurrenceLength, DEFAULT_MINIMUM_MEMORY_RECURRENCE_LENGTH);
    }

    public LongDependencyChainRule(int minimumChainLength, int minimumRecurrenceLength,
            int minimumMemoryRecurrenceLength) {
        this(minimumChainLength, minimumRecurrenceLength, minimumMemoryRecurrenceLength, Set.of());
    }

    public LongDependencyChainRule(int minimumChainLength, int minimumRecurrenceLength,
            int minimumMemoryRecurrenceLength, Set<String> runtimeRegisters) {
        if (minimumChainLength < 2 || minimumRecurrenceLength < 1 || minimumMemoryRecurrenceLength < 1) {
            throw new IllegalArgumentException("minimum lengths too short: " + minimumChainLength + ", "
                    + minimumRecurrenceLength + ", " + minimumMemoryRecurrenceLength);
        }
        this.minimumChainLength = minimumChainLength;
        this.minimumRecurrenceLength = minimumRecurrenceLength;
        this.minimumMemoryRecurrenceLength = minimumMemoryRecurrenceLength;
        this.runtimeRegisters = Set.copyOf(runtimeRegisters);
    }

    /**
     * The long dependency chains in {@code instructions}, which must be in address order,
     * with {@code samples} giving the samples taken on each instruction.
     */
    public List<DependencyChain> apply(
            List<Instruction> instructions, RegisterModel registers, ToLongFunction<Instruction> samples) {
        return apply(MethodGraphs.of(instructions, registers), samples);
    }

    /** As {@link #apply(List, RegisterModel, ToLongFunction)}, on graphs shared with other rules. */
    public List<DependencyChain> apply(MethodGraphs graphs, ToLongFunction<Instruction> samples) {
        RegisterModel registers = graphs.registers();
        ControlFlowGraph controlFlow = graphs.controlFlow();
        MemoryLocations memory = graphs.memoryLocations();
        DependencyGraph graph = graphs.memoryDependencies(false);
        // Built only if some access is indexed by a value its loop changes.
        DependencyGraph indexedGraph = memory.anyIndexed() ? graphs.memoryDependencies(true) : null;
        long[] sampleCounts = new long[graph.size()];
        long[] before = new long[graph.size() + 1];
        for (int i = 0; i < graph.size(); i++) {
            sampleCounts[i] = samples.applyAsLong(graph.instruction(i));
            before[i + 1] = before[i] + sampleCounts[i];
        }

        List<DependencyChain> findings = new ArrayList<>();
        // Certain recurrences, then those that hold if indexes repeat; each longest first, so
        // a recurrence inside a longer one is recognised and dropped.
        List<DependencyGraph.Recurrence> recurrences = new ArrayList<>(graph.recurrences());
        recurrences.sort(Comparator.comparingInt(DependencyGraph.Recurrence::length).reversed());
        int certain = recurrences.size();
        if (indexedGraph != null) {
            List<DependencyGraph.Recurrence> indexed = new ArrayList<>(indexedGraph.indexedRecurrences());
            indexed.sort(Comparator.comparingInt(DependencyGraph.Recurrence::length).reversed());
            recurrences.addAll(indexed);
        }
        List<BitSet> reported = new ArrayList<>();
        // Every reported recurrence's instructions: its cycle, and the loads and address
        // arithmetic feeding it.
        List<BitSet> reportedInstructions = new ArrayList<>();
        for (int r = 0; r < recurrences.size(); r++) {
            DependencyGraph.Recurrence recurrence = recurrences.get(r);
            DependencyGraph found = r < certain ? graph : indexedGraph;
            boolean throughMemory = recurrence.carrier() != DependencyGraph.Carrier.REGISTER;
            if (throughMemory ? !reportable(found, recurrence, registers)
                    : recurrence.length() < minimumRecurrenceLength) {
                continue;
            }
            if (containedInAny(recurrence.cycle(), reported)) {
                continue;
            }
            reported.add(Bits.of(recurrence.cycle()));
            ControlFlowGraph.Loop loop = controlFlow.loops().get(recurrence.loop());
            long loopSamples = 0;
            for (int i = 0; i < graph.size(); i++) {
                if (loop.contains(controlFlow.blockOf(i))) {
                    loopSamples += sampleCounts[i];
                }
            }
            long header = graph.instruction(controlFlow.blocks().get(loop.header()).start()).address();
            int producer = recurrence.cycle().get(recurrence.length() - 1);
            List<Integer> chain = new ArrayList<>(found.dependenciesWithin(producer, recurrence.loop()));
            for (int i : recurrence.cycle()) {
                if (!chain.contains(i)) {
                    chain.add(i);
                }
            }
            chain.addAll(found.storesOf(chain, recurrence.loop()));
            chain = chain.stream().distinct().sorted().toList();
            reportedInstructions.add(Bits.of(chain));
            Optional<DependencyChain.CarriedMemory> carriedMemory = recurrence.carrier() == DependencyGraph.Carrier.REGISTER
                    ? Optional.empty()
                    : Optional.of(new DependencyChain.CarriedMemory(recurrence.register(),
                            recurrence.carrier() == DependencyGraph.Carrier.INDEXED_MEMORY));
            findings.add(new DependencyChain(DependencyChain.Kind.LOOP_CARRIED, instructions(graph, chain),
                    instructions(graph, recurrence.cycle()), sum(sampleCounts, chain), loopSamples,
                    throughMemory ? Optional.empty() : Optional.of(recurrence.register()),
                    OptionalLong.of(header), carriedMemory));
        }

        // Straight-line chains along the paths the samples show are taken: a chain through
        // an arm that wasn't run, or out into a slow path, says nothing about the code that
        // ran. Without samples, or with every block taken, the graph's own chains.
        BitSet taken = TakenPaths.of(controlFlow, sampleCounts);
        DependencyGraph.StraightLineChains takenChains = taken.cardinality() == controlFlow.blocks().size()
                ? null : graph.chainsWithin(taken);
        for (int i = 0; i < graph.size(); i++) {
            int length = takenChains == null ? graph.chainLength(i) : takenChains.length(i);
            boolean extended = takenChains == null ? graph.isExtended(i) : takenChains.isExtended(i);
            if (length < minimumChainLength || extended) {
                continue;
            }
            int[] chain = takenChains == null ? graph.longestChainArray(i) : takenChains.chain(i);
            // A chain into a recurrence, such as the first element's load and then the
            // cycle, is part of the recurrence's finding.
            if (containedInAny(chain, reportedInstructions)) {
                continue;
            }
            int first = Integer.MAX_VALUE;
            int last = Integer.MIN_VALUE;
            long chainSamples = 0;
            List<Instruction> path = new ArrayList<>(chain.length);
            for (int index : chain) {
                first = Math.min(first, index);
                last = Math.max(last, index);
                chainSamples += sampleCounts[index];
                path.add(graph.instruction(index));
            }
            findings.add(new DependencyChain(DependencyChain.Kind.STRAIGHT_LINE, path, path,
                    chainSamples, before[last + 1] - before[first], Optional.empty(), OptionalLong.empty()));
        }
        findings.sort(Comparator.comparingLong(DependencyChain::samples).reversed()
                .thenComparing(Comparator.comparingInt(DependencyChain::criticalPathLength).reversed()));
        return findings;
    }

    /** {@link #apply(List, RegisterModel, ToLongFunction)} without samples. */
    public List<DependencyChain> apply(List<Instruction> instructions, RegisterModel registers) {
        return apply(instructions, registers, instruction -> 0);
    }

    private boolean reportable(DependencyGraph graph, DependencyGraph.Recurrence recurrence, RegisterModel registers) {
        if (recurrence.length() < minimumMemoryRecurrenceLength) {
            return false;
        }
        Optional<String> root = graph.carrierRoot(recurrence);
        if (root.isPresent() && (root.equals(registers.stackPointer()) || runtimeRegisters.contains(root.get()))) {
            return false;
        }
        boolean computes = false;
        for (int i : recurrence.cycle()) {
            Instruction instruction = graph.instruction(i);
            if (isAtomic(instruction)) {
                return false;
            }
            computes |= !isCopy(instruction, registers);
        }
        return computes;
    }

    // Moves a value without changing it: a plain load or store, or a register move.
    private static boolean isCopy(Instruction instruction, RegisterModel registers) {
        boolean memory = !registers.memoryAccesses(instruction).isEmpty();
        return memory ? instruction.kind() == InstructionKind.LOAD || instruction.kind() == InstructionKind.STORE
                || instruction.mnemonic().equals("mov")
                : registers.computedAddress(instruction).map(a -> a.getValue().displacement() == 0
                        && a.getValue().index() == null).orElse(false);
    }

    // An atomic update: FetchInLoopRule reports those.
    private static boolean isAtomic(Instruction instruction) {
        return instruction.kind() == InstructionKind.ATOMIC || instruction.mnemonic().startsWith("lock");
    }

    // Whether some one of the sets holds every index: asked of every straight-line chain
    // against every reported recurrence, so plain loops rather than streams of boxes.
    private static boolean containedInAny(List<Integer> indexes, List<BitSet> sets) {
        for (BitSet set : sets) {
            boolean all = true;
            for (int i = 0, n = indexes.size(); i < n && all; i++) {
                all = set.get(indexes.get(i));
            }
            if (all) {
                return true;
            }
        }
        return false;
    }

    private static boolean containedInAny(int[] indexes, List<BitSet> sets) {
        for (BitSet set : sets) {
            boolean all = true;
            for (int i = 0; i < indexes.length && all; i++) {
                all = set.get(indexes[i]);
            }
            if (all) {
                return true;
            }
        }
        return false;
    }

    private static List<Instruction> instructions(DependencyGraph graph, List<Integer> indexes) {
        List<Instruction> instructions = new ArrayList<>(indexes.size());
        for (int index : indexes) {
            instructions.add(graph.instruction(index));
        }
        return instructions;
    }

    private static long sum(long[] counts, List<Integer> indexes) {
        long sum = 0;
        for (int index : indexes) {
            sum += counts[index];
        }
        return sum;
    }
}
