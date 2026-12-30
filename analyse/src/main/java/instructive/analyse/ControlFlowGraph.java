package instructive.analyse;

import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;

/**
 * The basic blocks of a method's instructions and the control flow between them, with
 * its loops.
 *
 * <p>A block starts at the first instruction, at every branch target inside the method
 * and after every branch. A conditional branch continues at its target and at the next
 * instruction; an unconditional branch only at its target. Returns, indirect branches and
 * traps ({@link InstructionKind#EXCEPTION}) end a path; a branch out of the method leaves
 * it. Calls return, so they don't end a block, except uncommon traps' ({@link
 * CallEffects#isUncommonTrap}), which end a path; neither do words the disassembler
 * can't decode: in compiled code they are instructions it doesn't know (such as vector
 * extensions it doesn't classify), and data only ever follows a path's end.
 *
 * <p>Blocks are numbered in address order. {@link #reversePostorder()} orders them so
 * that, apart from loop back-edges, control only flows forward. Loops are the cycles closed
 * by those back-edges: each back-edge's cycle counts if it is natural (its header dominates
 * it) or makes no call, so cycles entered at more than one block (irreducible control flow,
 * as when C2 jumps into the middle of a loop that another path enters at its top) are loops
 * when they don't call.
 *
 * <p>Blocks the entry can't reach are roots of their own, in address order, since code is
 * entered from outside too: stubs, handlers, and an OSR compilation's body, whose code
 * starts with a trap ({@code brk #0}) because nothing enters there ({@link #entry()} is
 * the body's root). Dominance is within each root's tree, so loops are found in all of
 * them; edges from a later tree into an earlier one are ignored, which leaves the entry's
 * tree as if the others weren't there.
 */
public final class ControlFlowGraph {

    /**
     * A straight run of instructions [{@code start}, {@code end}).
     *
     * <p>The edge arrays are the graph's own, not copies, so callers must not change them.
     *
     * @param successors   blocks control can continue to, in no particular order
     * @param predecessors blocks control can come from
     */
    public record BasicBlock(int index, int start, int end, int[] successors, int[] predecessors) {
        /** Whether control can continue from this block to {@code block}. */
        public boolean hasSuccessor(int block) {
            for (int successor : successors) {
                if (successor == block) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof BasicBlock other && index == other.index && start == other.start && end == other.end
                    && Arrays.equals(successors, other.successors) && Arrays.equals(predecessors, other.predecessors);
        }

        @Override
        public int hashCode() {
            return ((index * 31 + start) * 31 + end) * 31 + Arrays.hashCode(successors) * 31
                    + Arrays.hashCode(predecessors);
        }

        @Override
        public String toString() {
            return "BasicBlock[index=" + index + ", start=" + start + ", end=" + end + ", successors="
                    + Arrays.toString(successors) + ", predecessors=" + Arrays.toString(predecessors) + "]";
        }
    }

    /**
     * A loop: the blocks that reach back-edges to its header without passing through it,
     * among those the depth-first search from the root reached through the header.
     *
     * @param header  the block every iteration starts at: the target of the back-edges
     * @param blocks  the blocks in the loop, header included
     * @param natural whether the header dominates every block of the loop, so the loop is
     *                only entered at its header; otherwise it is also entered at other
     *                blocks, its cycles entered there make no call, and the header is where
     *                the depth-first search entered it
     */
    public record Loop(int header, BitSet blocks, boolean natural) {
        public Loop {
            blocks = (BitSet) blocks.clone();
        }

        @Override
        public BitSet blocks() {
            return (BitSet) blocks.clone();
        }

        public boolean contains(int block) {
            return blocks.get(block);
        }

        public int size() {
            return blocks.cardinality();
        }
    }

    private final List<Instruction> instructions;
    private final List<BasicBlock> blocks;
    private final int[] blockOf;
    private final int[] reversePostorder;
    private final int[] orderOf;
    private final int[] rootOf;
    private final int[] preorder;
    private final int[] postorder;
    private final int entry;
    private final List<Loop> loops;
    private final int[] innermostLoop;
    private final int[] segmentOfBlock;
    private final BitSet patchedEntries;
    private final int[] dominator;
    // Each instruction's address, ascending (the code is in address order).
    private final long[] addresses;

    private ControlFlowGraph(List<Instruction> instructions, long[] addresses, List<BasicBlock> blocks, int[] blockOf,
            int[] segmentOfBlock, BitSet patchedEntries) {
        this.instructions = instructions;
        this.addresses = addresses;
        this.patchedEntries = patchedEntries;
        this.blocks = blocks;
        this.blockOf = blockOf;
        this.segmentOfBlock = segmentOfBlock;
        this.rootOf = new int[blocks.size()];
        this.preorder = new int[blocks.size()];
        this.postorder = new int[blocks.size()];
        this.reversePostorder = computeReversePostorder(blocks, rootOf, preorder, postorder);
        this.orderOf = new int[blocks.size()];
        for (int i = 0; i < reversePostorder.length; i++) {
            orderOf[reversePostorder[i]] = i;
        }
        this.entry = findEntry();
        this.dominator = dominators();
        this.loops = findLoops();
        this.innermostLoop = new int[blocks.size()];
        Arrays.fill(innermostLoop, -1);
        for (int block = 0; block < blocks.size(); block++) {
            for (int loop = 0; loop < loops.size(); loop++) {
                if (loops.get(loop).contains(block)
                        && (innermostLoop[block] < 0 || loops.get(loop).size() < loops.get(innermostLoop[block]).size())) {
                    innermostLoop[block] = loop;
                }
            }
        }
    }

    /**
     * The segment a block is in: 0 for a method's own code, else the copy of a spliced
     * stub it is in ({@link SplicedCode}), numbered in splicing order from 1.
     */
    public int segment(int block) {
        return segmentOfBlock[block];
    }

    /**
     * Whether the instruction at {@code index} is a patched entry: a jump out of the method
     * that HotSpot wrote over the {@code nop} at its verified entry when it made the method
     * not entrant (replaced by another compilation, or deoptimised), so calls still arriving
     * go to a stub that sends them to the method's current code. The graph continues past
     * it into the body as the method was compiled, which nothing else reaches.
     */
    public boolean isPatchedEntry(int index) {
        return patchedEntries.get(index);
    }

    /**
     * Whether block {@code a} dominates block {@code b}: every path from {@code b}'s root to
     * it passes through {@code a}. A block dominates itself; blocks of different roots' trees
     * never dominate one another.
     */
    public boolean dominates(int a, int b) {
        return dominates(dominator, a, b);
    }

    /**
     * Whether block {@code block} runs on every iteration of {@code loop}: it dominates every
     * block of the loop that branches back to its header.
     */
    public boolean runsEveryIteration(int block, Loop loop) {
        boolean latch = false;
        // The loop's own set, not a copy of it (blocks() copies): only read.
        BitSet members = loop.blocks;
        for (int b = members.nextSetBit(0); b >= 0; b = members.nextSetBit(b + 1)) {
            if (blocks.get(b).hasSuccessor(loop.header())) {
                latch = true;
                if (!dominates(block, b)) {
                    return false;
                }
            }
        }
        return latch && loop.contains(block);
    }

    /** The control flow graph of {@code instructions}, which must be in address order. */
    public static ControlFlowGraph of(List<Instruction> instructions) {
        return of(instructions, new int[] {instructions.size()}, null);
    }

    /**
     * The control flow graph of instructions in address order, made of {@code segments}
     * that are each code of their own (a method, then copies of the stubs it calls, as
     * {@link SplicedCode} lays them out): {@code segmentEnds} are their ends, ascending, the
     * last the instructions' size. Control never falls through from one segment into the
     * next, and a direct branch only reaches its own segment. {@code continuations} gives,
     * by instruction (-1 for none; null for none at all), where an instruction continues
     * instead of the next or nowhere: a
     * call at the copy of its callee, the copy's returns after the call. Each ends its
     * block, and its continuation starts one; a call with a continuation also starts its
     * own block, so a spliced stub's block starts with the call that enters it.
     */
    static ControlFlowGraph of(List<Instruction> instructions, int[] segmentEnds, int[] continuations) {
        List<Instruction> code = List.copyOf(instructions);
        int size = code.size();
        long[] addresses = new long[size];
        for (int i = 0; i < size; i++) {
            addresses[i] = code.get(i).address();
        }
        // Where control goes from each instruction other than by falling through: a direct
        // branch's target in its own segment, and any continuation.
        int[] segmentEnd = new int[size];
        int[][] jumps = new int[size][];
        boolean[] targeted = new boolean[size];
        for (int i = 0, segment = 0; i < size; i++) {
            while (i >= segmentEnds[segment]) {
                segment++;
            }
            segmentEnd[i] = segmentEnds[segment];
            Instruction instruction = code.get(i);
            int target = branchTarget(instruction, addresses);
            boolean inSegment = target >= 0 && target >= (segment == 0 ? 0 : segmentEnds[segment - 1])
                    && target < segmentEnd[i];
            int continuation = continuations == null ? -1 : continuations[i];
            jumps[i] = inSegment && continuation >= 0 ? new int[] {target, continuation}
                    : inSegment ? new int[] {target}
                    : continuation >= 0 ? new int[] {continuation}
                    : new int[0];
            for (int jump : jumps[i]) {
                targeted[jump] = true;
            }
        }
        // A method made not entrant has its verified entry's nop overwritten with a jump out
        // of the method, and nothing else reaches the body after it: an unconditional branch
        // out of the method's own code (not a stub's copy) at its first instruction or at a
        // branch target (the verified entry after an inline cache check), followed by an
        // instruction nothing reaches. It continues to the body.
        BitSet patchedEntries = new BitSet();
        for (int i = 0; i + 1 < segmentEnds[0]; i++) {
            Instruction instruction = code.get(i);
            if (instruction.kind() == InstructionKind.BRANCH && instruction.branchTarget().isPresent()
                    && jumps[i].length == 0 && (i == 0 || targeted[i]) && !targeted[i + 1]) {
                patchedEntries.set(i);
                jumps[i] = new int[] {i + 1};
            }
        }
        // Blocks start at the entry, at every jump's destination, at a call that continues
        // elsewhere (so a spliced stub's block starts with the call entering it), and after
        // every instruction that doesn't simply fall through.
        boolean[] fallsThrough = new boolean[size];
        boolean[] leader = new boolean[size];
        for (int i = 0; i < size; i++) {
            Instruction instruction = code.get(i);
            boolean continues = continuations != null && continuations[i] >= 0;
            fallsThrough[i] = !continues && fallsThrough(instruction) && i + 1 < segmentEnd[i]
                    && !CallEffects.isUncommonTrap(code, i);
            leader[i] |= i == 0 || (continues && isCall(instruction));
            for (int jump : jumps[i]) {
                leader[jump] = true;
            }
            if (i + 1 < size && (endsBlock(instruction) || jumps[i].length > 0 || !fallsThrough[i])) {
                leader[i + 1] = true;
            }
        }
        int[] blockOf = new int[size];
        List<int[]> ranges = new ArrayList<>();
        for (int i = 0; i < size; i++) {
            if (leader[i]) {
                ranges.add(new int[] {i, i});
            }
            blockOf[i] = ranges.size() - 1;
            ranges.get(ranges.size() - 1)[1] = i + 1;
        }
        // Edges: each block's successors in the order found (its jumps, then falling through),
        // each once, and each block's predecessors in the order their edges were found.
        int blockCount = ranges.size();
        int[][] successors = new int[blockCount][];
        int[] predecessorCount = new int[blockCount];
        int[] found = new int[3];
        for (int b = 0; b < blockCount; b++) {
            int last = ranges.get(b)[1] - 1;
            int count = 0;
            for (int jump : jumps[last]) {
                count = addEdge(found, count, blockOf[jump]);
            }
            if (fallsThrough[last]) {
                count = addEdge(found, count, blockOf[last + 1]);
            }
            successors[b] = count == 0 ? NO_BLOCKS : Arrays.copyOf(found, count);
            for (int s : successors[b]) {
                predecessorCount[s]++;
            }
        }
        int[][] predecessors = new int[blockCount][];
        for (int b = 0; b < blockCount; b++) {
            predecessors[b] = predecessorCount[b] == 0 ? NO_BLOCKS : new int[predecessorCount[b]];
            predecessorCount[b] = 0;
        }
        for (int b = 0; b < blockCount; b++) {
            for (int s : successors[b]) {
                predecessors[s][predecessorCount[s]++] = b;
            }
        }
        List<BasicBlock> blocks = new ArrayList<>();
        int[] segmentOfBlock = new int[ranges.size()];
        for (int b = 0, segment = 0; b < ranges.size(); b++) {
            blocks.add(new BasicBlock(b, ranges.get(b)[0], ranges.get(b)[1], successors[b], predecessors[b]));
            while (ranges.get(b)[0] >= segmentEnds[segment]) {
                segment++;
            }
            segmentOfBlock[b] = segment;
        }
        return new ControlFlowGraph(code, addresses, List.copyOf(blocks), blockOf, segmentOfBlock, patchedEntries);
    }

    private static final int[] NO_BLOCKS = {};

    // Adds an edge to `to` to the `count` found so far unless already there; the new count.
    private static int addEdge(int[] found, int count, int to) {
        for (int k = 0; k < count; k++) {
            if (found[k] == to) {
                return count;
            }
        }
        found[count] = to;
        return count + 1;
    }

    // The index of a direct branch's target, if it is one of the instructions, else -1.
    private static int branchTarget(Instruction instruction, long[] addresses) {
        if (instruction.kind() != InstructionKind.BRANCH && instruction.kind() != InstructionKind.CONDITIONAL_BRANCH) {
            return -1;
        }
        return instruction.branchTarget().isPresent() ? indexOf(addresses, instruction.branchTarget().getAsLong()) : -1;
    }

    private static int indexOf(long[] addresses, long address) {
        int index = java.util.Arrays.binarySearch(addresses, address);
        return index >= 0 ? index : -1;
    }

    /** The index of the instruction at {@code address}, or -1 if none starts there. */
    public int indexOfAddress(long address) {
        return indexOf(addresses, address);
    }

    private static boolean isCall(Instruction instruction) {
        return instruction.kind() == InstructionKind.CALL || instruction.kind() == InstructionKind.INDIRECT_CALL;
    }

    private static boolean endsBlock(Instruction instruction) {
        return switch (instruction.kind()) {
            case BRANCH, CONDITIONAL_BRANCH, INDIRECT_BRANCH, RETURN, EXCEPTION -> true;
            default -> false;
        };
    }

    private static boolean fallsThrough(Instruction instruction) {
        return switch (instruction.kind()) {
            case BRANCH, INDIRECT_BRANCH, RETURN, EXCEPTION -> false;
            default -> true;
        };
    }

    // Depth-first from the entry; blocks it can't reach follow, as further roots. Fills in
    // each block's root, and its preorder and postorder numbers.
    private static int[] computeReversePostorder(List<BasicBlock> blocks, int[] rootOf, int[] preorder,
            int[] postorder) {
        int size = blocks.size();
        boolean[] visited = new boolean[size];
        // Blocks in reverse postorder, filled from the end as they finish.
        int[] order = new int[size];
        int finished = 0;
        int visits = 0;
        // The search's stack: each frame's block and the next of its successors to try.
        int[] stackBlock = new int[size];
        int[] stackNext = new int[size];
        for (int root = 0; root < size; root++) {
            if (visited[root]) {
                continue;
            }
            int depth = 0;
            stackBlock[depth] = root;
            stackNext[depth++] = 0;
            visited[root] = true;
            rootOf[root] = root;
            preorder[root] = visits++;
            while (depth > 0) {
                int top = depth - 1;
                int[] successors = blocks.get(stackBlock[top]).successors();
                if (stackNext[top] < successors.length) {
                    int next = successors[stackNext[top]++];
                    if (!visited[next]) {
                        visited[next] = true;
                        rootOf[next] = rootOf[stackBlock[top]];
                        preorder[next] = visits++;
                        stackBlock[depth] = next;
                        stackNext[depth++] = 0;
                    }
                } else {
                    int block = stackBlock[--depth];
                    postorder[block] = finished;
                    order[size - 1 - finished++] = block;
                }
            }
        }
        return order;
    }

    // Block 0, unless it is a trap nothing reaches and that leads nowhere (an OSR
    // compilation's brk #0): then the next root in address order.
    private int findEntry() {
        if (blocks.isEmpty()) {
            return 0;
        }
        BasicBlock first = blocks.get(0);
        boolean deadTrap = first.predecessors().length == 0 && first.successors().length == 0
                && instructions.subList(first.start(), first.end()).stream()
                        .allMatch(instruction -> instruction.kind() == InstructionKind.EXCEPTION);
        if (deadTrap) {
            for (int block = 1; block < blocks.size(); block++) {
                if (rootOf[block] == block) {
                    return block;
                }
            }
        }
        return 0;
    }

    // Dominators (Cooper, Harvey and Kennedy) within each root's tree: a root dominates
    // itself, and only predecessors in the block's own tree count.
    private int[] dominators() {
        int size = blocks.size();
        int[] dominator = new int[size];
        Arrays.fill(dominator, -1);
        for (int block = 0; block < size; block++) {
            if (rootOf[block] == block) {
                dominator[block] = block;
            }
        }
        boolean changed = true;
        while (changed) {
            changed = false;
            for (int block : reversePostorder) {
                if (rootOf[block] == block) {
                    continue;
                }
                int idom = -1;
                for (int predecessor : blocks.get(block).predecessors()) {
                    if (dominator[predecessor] >= 0 && rootOf[predecessor] == rootOf[block]) {
                        idom = idom < 0 ? predecessor : intersect(dominator, predecessor, idom);
                    }
                }
                if (idom >= 0 && dominator[block] != idom) {
                    dominator[block] = idom;
                    changed = true;
                }
            }
        }
        return dominator;
    }

    private int intersect(int[] dominator, int a, int b) {
        while (a != b) {
            while (orderOf[a] > orderOf[b]) {
                a = dominator[a];
            }
            while (orderOf[b] > orderOf[a]) {
                b = dominator[b];
            }
        }
        return a;
    }

    private boolean dominates(int[] dominator, int a, int b) {
        if (dominator[b] < 0) {
            return false;
        }
        for (int block = b; ; block = dominator[block]) {
            if (block == a) {
                return true;
            }
            if (dominator[block] == block) {
                return false;
            }
        }
    }

    // Whether block b contains a call.
    private boolean calls(int b) {
        BasicBlock block = blocks.get(b);
        for (int i = block.start(); i < block.end(); i++) {
            if (isCall(instructions.get(i))) {
                return true;
            }
        }
        return false;
    }

    // Whether the depth-first search reached block b through block a (or b is a).
    private boolean descends(int a, int b) {
        return preorder[a] <= preorder[b] && postorder[b] <= postorder[a];
    }

    // The loops of the back-edges (retreating edges: to a block the depth-first search
    // reached the source through), after Havlak. A back-edge's cycle is the header and every
    // block that reaches the edge's source without passing through the header, among the
    // blocks reached through the header (not, say, unreachable padding that falls into a loop
    // entered by a branch to its middle). A header's loop is the union of its cycles that are
    // natural (the header dominates them: only entered there) or make no call. Calls other
    // than uncommon traps are assumed to return, so a cycle entered elsewhere as well (C2 jumps
    // into the middle of a loop that another path enters at its top) may not be one when it
    // calls: such cycles would nest in hot natural loops, which then aren't innermost
    // (list-add's hottest loop would be +0x90, not +0x350), and a Snappy decoder's fast loop
    // shares its header with an outer cycle through the general path's arraycopy call.
    private List<Loop> findLoops() {
        // By header: the union of the cycles kept.
        BitSet[] loopBlocks = new BitSet[blocks.size()];
        int[] work = new int[blocks.size()];
        for (BasicBlock block : blocks) {
            for (int header : block.successors()) {
                if (!isRetreating(block.index(), header)) {
                    continue;
                }
                BitSet cycle = new BitSet();
                cycle.set(header);
                // Each block is set before it is pushed, so the stack holds each at most once.
                int pending = 0;
                if (!cycle.get(block.index())) {
                    cycle.set(block.index());
                    work[pending++] = block.index();
                }
                while (pending > 0) {
                    for (int predecessor : blocks.get(work[--pending]).predecessors()) {
                        if (!cycle.get(predecessor) && descends(header, predecessor)) {
                            cycle.set(predecessor);
                            work[pending++] = predecessor;
                        }
                    }
                }
                if (dominatesAll(header, cycle) || cycle.stream().noneMatch(this::calls)) {
                    if (loopBlocks[header] == null) {
                        loopBlocks[header] = new BitSet();
                    }
                    loopBlocks[header].or(cycle);
                }
            }
        }
        // In order of header, as the loops are numbered.
        List<Loop> loops = new ArrayList<>();
        for (int header = 0; header < loopBlocks.length; header++) {
            if (loopBlocks[header] != null) {
                loops.add(new Loop(header, loopBlocks[header], dominatesAll(header, loopBlocks[header])));
            }
        }
        return List.copyOf(loops);
    }

    private boolean dominatesAll(int header, BitSet blocks) {
        return blocks.stream().allMatch(block -> dominates(dominator, header, block));
    }

    public List<Instruction> instructions() {
        return instructions;
    }

    public List<BasicBlock> blocks() {
        return blocks;
    }

    /** The block instruction {@code index} is in. */
    public int blockOf(int index) {
        return blockOf[index];
    }

    /**
     * The blocks in reverse postorder. Each root's tree is in reverse postorder, the trees
     * of later roots first, so the entry isn't first when the method has blocks it can't
     * reach (stubs, padding): use {@link #entry()} for that.
     */
    public int[] reversePostorder() {
        return reversePostorder.clone();
    }

    /**
     * The block the method is entered at: block 0, or for an OSR compilation, whose code
     * starts with a trap nothing reaches, the first block after it that is a root.
     */
    public int entry() {
        return entry;
    }

    /** The position of {@code block} in {@link #reversePostorder()}. */
    public int order(int block) {
        return orderOf[block];
    }

    /**
     * Whether the edge from {@code from} to {@code to} goes back in reverse postorder:
     * a loop back-edge, or in irreducible control flow another edge that closes a cycle.
     */
    public boolean isRetreating(int from, int to) {
        return orderOf[to] <= orderOf[from];
    }

    public List<Loop> loops() {
        return loops;
    }

    /** The index in {@link #loops()} of the innermost loop containing {@code block}, or -1. */
    public int innermostLoop(int block) {
        return innermostLoop[block];
    }
}
