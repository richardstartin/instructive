package instructive.analyse;

import instructive.disassemble.Instruction;
import instructive.disassemble.RegisterModel;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Objects;

/**
 * A method's code and the graphs the rules analyse it with, built once and shared by every
 * rule: the control flow graph at once, the rest when first asked for. Building them was
 * most of each rule's cost, and every rule built its own.
 *
 * <p>The graphs are immutable, but this holder fills itself in lazily, and register models
 * reuse their matchers: one instance must not be used by more than one thread at a time.
 */
public final class MethodGraphs {

    private final RegisterModel registers;
    private final ControlFlowGraph controlFlow;
    private DependencyGraph.RegisterFlow registerFlow;
    private DependencyGraph dependencies;
    private MemoryLocations memory;
    private DependencyGraph exactMemoryDependencies;
    private DependencyGraph indexedMemoryDependencies;
    private List<BitSet> loopBodies;
    private List<BitSet> cycles;
    private int[] smallestLoopByBlock;
    private long[] takenPathsSamples;
    private BitSet takenPaths;
    private CardMarkModel cardModel;
    private CardRegions cardRegions;

    // Where the graphs are solved: the analysis's, reused from method to method.
    private final Scratch scratch;

    private MethodGraphs(ControlFlowGraph controlFlow, RegisterModel registers, Scratch scratch) {
        this.controlFlow = Objects.requireNonNull(controlFlow);
        this.scratch = Objects.requireNonNull(scratch);
        // Remembered per instruction: the graphs and rules ask about the same instructions.
        this.registers = CachingRegisterModel.of(registers, controlFlow);
    }

    /**
     * The graphs of {@code code}, which must be in address order; {@code registers} may be
     * null for rules that only need control flow.
     */
    public static MethodGraphs of(List<Instruction> code, RegisterModel registers) {
        return new MethodGraphs(ControlFlowGraph.of(code), registers, new Scratch());
    }

    /** As {@link #of(List, RegisterModel)}, solving in {@code scratch}'s buffers. */
    public static MethodGraphs of(List<Instruction> code, RegisterModel registers, Scratch scratch) {
        return new MethodGraphs(ControlFlowGraph.of(code), registers, scratch);
    }

    /** The graphs of {@code controlFlow}'s code. */
    public static MethodGraphs of(ControlFlowGraph controlFlow, RegisterModel registers) {
        return new MethodGraphs(controlFlow, registers, new Scratch());
    }

    /** The instructions, in address order. */
    public List<Instruction> code() {
        return controlFlow.instructions();
    }

    public RegisterModel registers() {
        return Objects.requireNonNull(registers, "these graphs were built without a register model");
    }

    public ControlFlowGraph controlFlow() {
        return controlFlow;
    }

    /** Dependencies through registers: {@link DependencyGraph#of(ControlFlowGraph, RegisterModel)}. */
    public DependencyGraph dependencies() {
        if (dependencies == null) {
            dependencies = DependencyGraph.of(controlFlow, registerFlow());
        }
        return dependencies;
    }

    // The registers' reaching definitions, which every dependency graph of the method shares.
    private DependencyGraph.RegisterFlow registerFlow() {
        if (registerFlow == null) {
            registerFlow = new DependencyGraph.RegisterFlow(controlFlow, registers(), scratch);
        }
        return registerFlow;
    }

    /** The memory locations each access names: {@link MemoryLocations#of(ControlFlowGraph, RegisterModel)}. */
    public MemoryLocations memoryLocations() {
        if (memory == null) {
            memory = MemoryLocations.of(controlFlow, registers());
        }
        return memory;
    }

    /**
     * Dependencies through registers and {@link #memoryLocations()}, indexed locations
     * matched or not: {@link DependencyGraph#of(ControlFlowGraph, RegisterModel, MemoryLocations, boolean)}.
     */
    public DependencyGraph memoryDependencies(boolean indexed) {
        if (indexed) {
            if (indexedMemoryDependencies == null) {
                indexedMemoryDependencies = DependencyGraph.withMemory(dependencies(), registerFlow(), memoryLocations(), true);
            }
            return indexedMemoryDependencies;
        }
        if (exactMemoryDependencies == null) {
            exactMemoryDependencies = DependencyGraph.withMemory(dependencies(), registerFlow(), memoryLocations(), false);
        }
        return exactMemoryDependencies;
    }

    /**
     * The blocks on paths the samples show are taken ({@link TakenPaths#of}), given each
     * instruction's {@code samples}; remembered for the last samples asked (compared by
     * contents), so rules given the same samples share one answer. Shared: callers mustn't
     * change it.
     */
    BitSet takenPaths(long[] samples) {
        if (takenPaths == null || !java.util.Arrays.equals(samples, takenPathsSamples)) {
            takenPaths = TakenPaths.of(controlFlow, samples);
            takenPathsSamples = samples.clone();
        }
        return takenPaths;
    }

    /**
     * Each loop's instructions, by loop index ({@link ControlFlowGraph#loops()}): the
     * instructions of its blocks. Shared: callers mustn't change them.
     */
    List<BitSet> loopBodies() {
        if (loopBodies == null) {
            List<BitSet> bodies = new ArrayList<>();
            for (ControlFlowGraph.Loop loop : controlFlow.loops()) {
                BitSet body = new BitSet();
                BitSet blocks = loop.blocks();
                for (int block = blocks.nextSetBit(0); block >= 0; block = blocks.nextSetBit(block + 1)) {
                    ControlFlowGraph.BasicBlock basicBlock = controlFlow.blocks().get(block);
                    body.set(basicBlock.start(), basicBlock.end());
                }
                bodies.add(body);
            }
            loopBodies = List.copyOf(bodies);
        }
        return loopBodies;
    }

    /**
     * The smallest loop containing instruction {@code i}, by loop index, or -1: of equal
     * sizes (instructions in {@link #loopBodies()}), the first.
     */
    int smallestLoop(int i) {
        if (smallestLoopByBlock == null) {
            int[] smallest = new int[controlFlow.blocks().size()];
            java.util.Arrays.fill(smallest, -1);
            List<BitSet> bodies = loopBodies();
            int[] sizes = new int[bodies.size()];
            for (int loop = 0; loop < sizes.length; loop++) {
                sizes[loop] = bodies.get(loop).cardinality();
            }
            List<ControlFlowGraph.Loop> loops = controlFlow.loops();
            for (int loop = 0; loop < loops.size(); loop++) {
                BitSet blocks = loops.get(loop).blocks();
                for (int block = blocks.nextSetBit(0); block >= 0; block = blocks.nextSetBit(block + 1)) {
                    if (smallest[block] == -1 || sizes[loop] < sizes[smallest[block]]) {
                        smallest[block] = loop;
                    }
                }
            }
            smallestLoopByBlock = smallest;
        }
        return smallestLoopByBlock[controlFlow.blockOf(i)];
    }

    /** {@link Cycles#of} the control flow. Shared: callers mustn't change them. */
    List<BitSet> cycles() {
        if (cycles == null) {
            cycles = List.copyOf(Cycles.of(controlFlow));
        }
        return cycles;
    }

    /** The card rules' shared work for {@code model}; rebuilt if asked for another model. */
    CardRegions cardRegions(CardMarkModel model) {
        if (cardRegions == null || cardModel != model) {
            cardRegions = new CardRegions(this, model);
            cardModel = model;
        }
        return cardRegions;
    }
}
