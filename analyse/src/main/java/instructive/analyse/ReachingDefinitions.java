package instructive.analyse;

import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.ToIntFunction;

/**
 * Reaching definitions of a set of names, registers or memory locations, at every
 * instruction: for each name an instruction reads, the instructions whose writes of it reach
 * there, around the whole graph ({@link #all}) and without retreating edges
 * ({@link #forward}). Definitions of different names never interact, so registers and
 * memory locations can be solved apart and the results put together, and one register
 * solution serves every graph of a method.
 *
 * <p>Every (instruction, name written) pair is a definition. A name's definitions are
 * numbered contiguously, in instruction order: killing a name clears its range, and its
 * reaching writers are the set bits in that range, in ascending instruction order. An
 * instruction whose usage is unknown defines nothing and kills everything.
 */
final class ReachingDefinitions {

    private static final int[] NONE = new int[0];
    // Each read's writers, as rows of slots: instruction i's read r is slot readStart[i] + r.
    private final int[] readStart;
    // Solved when first asked: users of forwardWithin/allWithin need neither.
    private Relation all;
    private Relation forward;
    // Each name's number (-1 for a name with none); each instruction's written names.
    private final ToIntFunction<String> ids;
    private final int[][] writtenIds;
    // What a solve needs, kept for solving again within some of the blocks (forwardWithin).
    private final ControlFlowGraph controlFlow;
    private final Effects effects;
    private final boolean[] known;
    private final int[][] readIds;
    private final int[] writeStart;
    private final int[] definitions;
    private final int[] start;
    private final int[] instruction;
    private final MemoryLocations memory;
    private final int[] frameIds;
    private final int words;
    private final Scratch scratch;

    /**
     * Solves for {@code reads[i]} at each instruction {@code i}, given what each writes
     * ({@code writes[i]}, distinct) and whether its usage is {@code known}.
     */
    static ReachingDefinitions ofNames(ControlFlowGraph controlFlow, boolean[] known, String[][] reads,
            String[][] writes, Scratch scratch, MemoryLocations memory) {
        int size = reads.length;
        // Each name written by a known instruction, numbered as met.
        Map<String, Integer> ids = new HashMap<>();
        int[][] writtenIds = new int[size][];
        for (int i = 0; i < size; i++) {
            if (!known[i] || writes[i].length == 0) {
                writtenIds[i] = NONE;
                continue;
            }
            int[] written = new int[writes[i].length];
            for (int k = 0; k < written.length; k++) {
                Integer id = ids.get(writes[i][k]);
                if (id == null) {
                    id = ids.size();
                    ids.put(writes[i][k], id);
                }
                written[k] = id;
            }
            writtenIds[i] = written;
        }
        int[][] readIds = new int[size][];
        for (int i = 0; i < size; i++) {
            if (reads[i].length == 0) {
                readIds[i] = NONE;
                continue;
            }
            readIds[i] = new int[reads[i].length];
            for (int r = 0; r < reads[i].length; r++) {
                Integer id = ids.get(reads[i][r]);
                readIds[i][r] = id == null ? -1 : id;
            }
        }
        // Moving the stack pointer kills the frame's definitions but leaves, for
        // instance, a field stored before a call visible to a load after it: the frame's
        // names.
        int[] frameIds = NONE;
        if (memory != null) {
            int[] found = new int[ids.size()];
            int n = 0;
            for (Map.Entry<String, Integer> entry : ids.entrySet()) {
                if (MemoryLocations.outsideSlot(entry.getKey())) {
                    found[n++] = entry.getValue();
                }
            }
            frameIds = n == 0 ? NONE : java.util.Arrays.copyOf(found, n);
        }
        return new ReachingDefinitions(controlFlow, known, readIds, writtenIds, ids.size(), scratch, name -> {
            Integer id = ids.get(name);
            return id == null ? -1 : id;
        }, memory, frameIds);
    }

    /**
     * Solves for names numbered from 0 to {@code names - 1}: {@code readIds[i]} at each
     * instruction {@code i} (-1 for a name nothing writes), given the names each writes
     * ({@code writtenIds[i]}, distinct; ignored where its usage isn't {@code known}), with
     * {@code ids} giving a name's number. The arrays are kept: callers mustn't change them.
     * The bit sets solved in are {@code scratch}'s.
     */
    ReachingDefinitions(ControlFlowGraph controlFlow, boolean[] known, int[][] readIds, int[][] writtenIds, int names,
            Scratch scratch, ToIntFunction<String> ids) {
        this(controlFlow, known, readIds, writtenIds, names, scratch, ids, null, NONE);
    }

    /**
     * As {@link #ReachingDefinitions(ControlFlowGraph, boolean[], int[][], int[][], int, Scratch, ToIntFunction)},
     * where an instruction that changes the frame ({@code memory}, if not null) kills the
     * definitions of the frame's names ({@code frameIds}).
     */
    private ReachingDefinitions(ControlFlowGraph controlFlow, boolean[] known, int[][] readIds, int[][] writtenIds,
            int names, Scratch scratch, ToIntFunction<String> ids, MemoryLocations memory, int[] frameIds) {
        int size = readIds.length;
        this.ids = ids;
        // How many definitions each name has.
        int[] counts = new int[names];
        for (int i = 0; i < size; i++) {
            if (!known[i]) {
                writtenIds[i] = NONE;
                continue;
            }
            for (int id : writtenIds[i]) {
                counts[id]++;
            }
        }
        this.writtenIds = writtenIds;
        int[] start = new int[names + 1];
        for (int n = 0; n < names; n++) {
            start[n + 1] = start[n] + counts[n];
        }
        int total = start[names];
        // Each definition's instruction; each instruction's definitions.
        int[] instruction = new int[total];
        // Instruction i's k-th write is definition definitions[writeStart[i] + k].
        int[] writeStart = new int[size + 1];
        for (int i = 0; i < size; i++) {
            writeStart[i + 1] = writeStart[i] + writtenIds[i].length;
        }
        int[] definitions = new int[total];
        int[] next = java.util.Arrays.copyOf(start, names);
        for (int i = 0; i < size; i++) {
            for (int k = 0; k < writtenIds[i].length; k++) {
                int definition = next[writtenIds[i][k]]++;
                instruction[definition] = i;
                definitions[writeStart[i] + k] = definition;
            }
        }
        // Each block's effect: the definitions it generates, and the names whose definitions
        // it kills (all of them after an instruction of unknown usage). Kept as lists, not as
        // sets as wide as every definition: a block writes a few names.
        List<ControlFlowGraph.BasicBlock> blocks = controlFlow.blocks();
        // Rows by block: the definitions each generates, the names it kills.
        Relation.Builder generatedBy = new Relation.Builder(blocks.size(), scratch);
        Relation.Builder killedBy = new Relation.Builder(blocks.size(), scratch);
        boolean[] killsEverything = new boolean[blocks.size()];
        // Per name: its last definition in the block, valid while generatedStamp is the
        // stamp (moved on at the block and at each instruction of unknown usage).
        int[] lastDefinition = new int[names];
        int[] generatedStamp = new int[names];
        int stamp = 0;
        boolean[] named = new boolean[names];
        int[] killed = new int[16];
        for (int b = 0; b < blocks.size(); b++) {
            ControlFlowGraph.BasicBlock block = blocks.get(b);
            stamp++;
            boolean killsAll = false;
            int killedCount = 0;
            for (int i = block.start(); i < block.end(); i++) {
                if (!known[i]) {
                    stamp++;
                    killsAll = true;
                    continue;
                }
                if (memory != null && memory.changesFrame(i)) {
                    // The frame's names are killed, and what the block wrote to them before
                    // isn't generated (stamps start at 1).
                    for (int id : frameIds) {
                        generatedStamp[id] = 0;
                        if (!named[id]) {
                            named[id] = true;
                            if (killedCount == killed.length) {
                                killed = java.util.Arrays.copyOf(killed, killedCount * 2);
                            }
                            killed[killedCount++] = id;
                        }
                    }
                }
                for (int k = 0; k < writtenIds[i].length; k++) {
                    int id = writtenIds[i][k];
                    lastDefinition[id] = definitions[writeStart[i] + k];
                    generatedStamp[id] = stamp;
                    if (!named[id]) {
                        named[id] = true;
                        if (killedCount == killed.length) {
                            killed = java.util.Arrays.copyOf(killed, killedCount * 2);
                        }
                        killed[killedCount++] = id;
                    }
                }
            }
            // The last definition of each name written since the last unknown instruction.
            for (int k = 0; k < killedCount; k++) {
                int id = killed[k];
                named[id] = false;
                killedBy.add(id);
                if (generatedStamp[id] == stamp) {
                    generatedBy.add(lastDefinition[id]);
                }
            }
            killedBy.endRow();
            generatedBy.endRow();
            killsEverything[b] = killsAll;
        }
        Effects effects = new Effects(generatedBy.build(), killedBy.build(), killsEverything);
        readStart = new int[size + 1];
        for (int i = 0; i < size; i++) {
            readStart[i + 1] = readStart[i] + readIds[i].length;
        }
        // Bit sets of definitions as words: the blocks' exits, a row each in one matrix, and
        // one to work in.
        int words = (total + 63) >>> 6;
        this.controlFlow = controlFlow;
        this.effects = effects;
        this.known = known;
        this.readIds = readIds;
        this.writeStart = writeStart;
        this.definitions = definitions;
        this.start = start;
        this.instruction = instruction;
        this.memory = memory;
        this.frameIds = frameIds;
        this.words = words;
        this.scratch = scratch;
    }

    /**
     * As {@link #forward}, along paths through {@code blocks} alone: definitions reach a
     * block only from its predecessors among them, and blocks outside define nothing. A read
     * in one of {@code blocks} has as writers only instructions in {@code blocks} whose
     * definitions reach it without leaving them. Rows of reads outside are of no use.
     */
    Relation forwardWithin(BitSet blocks) {
        return solve(true, blocks);
    }

    /**
     * As {@link #all}, along paths through {@code blocks} alone, as {@link #forwardWithin}
     * has them, retreating edges included: a definition may reach a read round a loop.
     */
    Relation allWithin(BitSet blocks) {
        return solve(false, blocks);
    }

    // Solves along forward edges only or round loops too, through `blocks` alone if not null.
    private Relation solve(boolean forwardOnly, BitSet blocks) {
        return solve(controlFlow, effects, known, readIds, writtenIds, writeStart, definitions, start, instruction,
                memory, frameIds, forwardOnly, blocks, words, readStart[readIds.length], scratch.blockRows(controlFlow.blocks().size(), words),
                scratch.bits(words), scratch);
    }

    /** How many names instruction {@code i} reads: its slots are {@code slot(i, 0)} onwards. */
    int readCount(int i) {
        return readStart[i + 1] - readStart[i];
    }

    /** The bit sets and buffers this solves in. */
    Scratch scratch() {
        return scratch;
    }

    /** The number of a name some known instruction writes, or -1 if none does. */
    int nameId(String name) {
        return ids.applyAsInt(name);
    }

    /** Whether instruction {@code i}'s known usage writes name {@code id}. */
    boolean writes(int i, int id) {
        for (int written : writtenIds[i]) {
            if (written == id) {
                return true;
            }
        }
        return false;
    }

    /** The slot of read {@code r} of instruction {@code i}: its row in {@link #all} and {@link #forward}. */
    int slot(int i, int r) {
        return readStart[i] + r;
    }

    /** The writers reaching each read, by {@linkplain #slot slot}, ascending. */
    Relation all() {
        if (all == null) {
            all = solve(false, null);
        }
        return all;
    }

    /**
     * As {@link #all}, without retreating edges: within one pass through the code. Each row
     * is part of the same row of {@link #all}, so equal to it when as long.
     */
    Relation forward() {
        if (forward == null) {
            forward = solve(true, null);
        }
        return forward;
    }

    // The definitions reaching a block's entry, into `into`: the union of its predecessors'
    // exits (rows of `out`, `words` long; without retreating edges if forwardOnly; only
    // predecessors in `within`, unless it is null).
    private static void entry(ControlFlowGraph controlFlow, List<ControlFlowGraph.BasicBlock> blocks, int block,
            long[][] out, int words, boolean forwardOnly, BitSet within, long[] into) {
        java.util.Arrays.fill(into, 0, words, 0);
        int[] predecessors = blocks.get(block).predecessors();
        for (int p = 0, n = predecessors.length; p < n; p++) {
            int predecessor = predecessors[p];
            if (forwardOnly && controlFlow.isRetreating(predecessor, block)
                    || within != null && !within.get(predecessor)) {
                continue;
            }
            or(into, out[predecessor], words);
        }
    }

    // into |= from, over the first `words` words (both have at least so many). A method of
    // its own, bounded by both lengths, so that C2 vectorises it: with no range check left
    // to hoist it needs no loop predicates, which it stops using once one has failed (a
    // trap) in the method holding the loop, and then left this loop scalar.
    private static void or(long[] into, long[] from, int words) {
        int n = Math.min(words, Math.min(into.length, from.length));
        for (int w = 0; w < n; w++) {
            into[w] |= from[w];
        }
    }

    // Clears bits [from, to) of `bits`.
    private static void clear(long[] bits, int from, int to) {
        if (from >= to) {
            return;
        }
        int first = from >>> 6;
        int last = (to - 1) >>> 6;
        long firstMask = -1L << from;
        long lastMask = -1L >>> -to;
        if (first == last) {
            bits[first] &= ~(firstMask & lastMask);
            return;
        }
        bits[first] &= ~firstMask;
        for (int w = first + 1; w < last; w++) {
            bits[w] = 0;
        }
        bits[last] &= ~lastMask;
    }

    // The first set bit of `bits` in [from, to), or -1.
    private static int nextSetBit(long[] bits, int from, int to) {
        if (from >= to) {
            return -1;
        }
        int w = from >>> 6;
        long word = bits[w] & (-1L << from);
        while (true) {
            if (word != 0) {
                int bit = (w << 6) + Long.numberOfTrailingZeros(word);
                return bit < to ? bit : -1;
            }
            if (++w << 6 >= to) {
                return -1;
            }
            word = bits[w];
        }
    }

    // The blocks' effects on the definitions reaching their ends: block b clears those of the
    // names of its row of `kills` (or all, if killsAll[b]), then sets its row of `generated`.
    private record Effects(Relation generated, Relation kills, boolean[] killsAll) {
        void apply(int block, long[] into, int words, int[] start) {
            if (killsAll[block]) {
                java.util.Arrays.fill(into, 0, words, 0);
            } else {
                for (int k = kills.start(block), e = kills.end(block); k < e; k++) {
                    int id = kills.value(k);
                    clear(into, start[id], start[id + 1]);
                }
            }
            for (int k = generated.start(block), e = generated.end(block); k < e; k++) {
                int definition = generated.value(k);
                into[definition >>> 6] |= 1L << definition;
            }
        }
    }

    private static Relation solve(ControlFlowGraph controlFlow, Effects effects, boolean[] known,
            int[][] readIds, int[][] writtenIds, int[] writeStart, int[] definitions, int[] start, int[] instruction,
            MemoryLocations memory, int[] frameIds, boolean forwardOnly, BitSet within, int words, int slots, long[][] out,
            long[] exit, Scratch scratch) {
        fixpoint(controlFlow, effects, forwardOnly, within, words, start, out, exit);
        return writers(controlFlow, known, readIds, writtenIds, writeStart, definitions, start, instruction, memory,
                frameIds, forwardOnly, within, words, slots, out, exit, scratch);
    }

    // Solves for each block's exit, into `out`'s rows (empty when called), working in `exit`.
    // Apart from writers, so that the loops over rows compile in a small unit: inlined into
    // the whole of the solve, C2 left the union of predecessors' rows scalar.
    private static void fixpoint(ControlFlowGraph controlFlow, Effects effects, boolean forwardOnly, BitSet within,
            int words, int[] start, long[][] out, long[] exit) {
        List<ControlFlowGraph.BasicBlock> blocks = controlFlow.blocks();
        int count = blocks.size();
        // Only each block's exit is kept (`out`'s rows, empty): its entry is the union of its
        // predecessors' exits, worked out again where needed, in `exit`.
        int[] order = controlFlow.reversePostorder();
        // A block is evaluated again only when a predecessor's exit changed: the same
        // fixpoint as passes over every block, without the passes that confirm it.
        boolean[] dirty = new boolean[count];
        java.util.Arrays.fill(dirty, true);
        boolean changed = true;
        while (changed) {
            changed = false;
            for (int block : order) {
                if (!dirty[block]) {
                    continue;
                }
                dirty[block] = false;
                if (within != null && !within.get(block)) {
                    // Defines nothing: its exit stays empty.
                    continue;
                }
                entry(controlFlow, blocks, block, out, words, forwardOnly, within, exit);
                effects.apply(block, exit, words, start);
                if (java.util.Arrays.mismatch(exit, 0, words, out[block], 0, words) >= 0) {
                    System.arraycopy(exit, 0, out[block], 0, words);
                    changed = true;
                    for (int successor : blocks.get(block).successors()) {
                        dirty[successor] = true;
                    }
                }
            }
            // Without retreating edges every edge goes forward in reverse postorder (a
            // retreating edge is one that doesn't), so each block's predecessors were solved
            // before it: one pass is the fixpoint.
            if (forwardOnly) {
                break;
            }
        }
    }

    // Each read's writers, given each block's exit (`out`'s rows), working in `exit`.
    private static Relation writers(ControlFlowGraph controlFlow, boolean[] known, int[][] readIds,
            int[][] writtenIds, int[] writeStart, int[] definitions, int[] start, int[] instruction,
            MemoryLocations memory, int[] frameIds, boolean forwardOnly, BitSet within, int words, int slots,
            long[][] out, long[] exit, Scratch scratch) {
        List<ControlFlowGraph.BasicBlock> blocks = controlFlow.blocks();
        // Each read's writers. Within a block, a read of a name the block has written has
        // the last of those writes as its one writer, and after an instruction of unknown
        // usage a name not written since has none; only reads before those need the
        // definitions reaching the block's entry, worked out once per block if any read
        // needs them, and scanned once per name.
        int names = start.length - 1;
        // Rows in slot order: blocks cover the instructions in order.
        Relation.Builder reaching = new Relation.Builder(slots, scratch);
        long[] state = exit;
        // Per name: its last definition in the block, valid while lastStamp is the stamp;
        // its writers at the block's entry, valid while scanStamp is the block's: the
        // values scannedFrom to scannedTo of the rows built.
        int[] lastDefinition = new int[names];
        int[] lastStamp = new int[names];
        int[] scanStamp = new int[names];
        int[] scannedFrom = new int[names];
        int[] scannedTo = new int[names];
        // Per frame name: the block's stamp once a change of frame in it has killed the
        // name's definitions, so a read of it after has none until the block writes it.
        int[] frameKilled = new int[names];
        int stamp = 0;
        for (ControlFlowGraph.BasicBlock block : blocks) {
            int blockStamp = ++stamp;
            boolean entryKnown = false;
            boolean killedAll = false;
            for (int i = block.start(); i < block.end(); i++) {
                for (int r = 0; r < readIds[i].length; r++) {
                    int id = readIds[i][r];
                    if (id < 0 || start[id] == start[id + 1]) {
                        // Nothing writes it (numbers are shared beyond this code).
                    } else if (lastStamp[id] == stamp) {
                        reaching.add(instruction[lastDefinition[id]]);
                    } else if (killedAll || frameKilled[id] == blockStamp) {
                        // Killed by an instruction of unknown usage or a change of frame, not
                        // written since.
                    } else if (scanStamp[id] == blockStamp) {
                        reaching.repeat(scannedFrom[id], scannedTo[id]);
                    } else {
                        if (!entryKnown) {
                            entry(controlFlow, blocks, block.index(), out, words, forwardOnly, within, state);
                            entryKnown = true;
                        }
                        scannedFrom[id] = reaching.position();
                        int end = start[id + 1];
                        for (int d = nextSetBit(state, start[id], end); d >= 0; d = nextSetBit(state, d + 1, end)) {
                            reaching.add(instruction[d]);
                        }
                        scannedTo[id] = reaching.position();
                        scanStamp[id] = blockStamp;
                    }
                    reaching.endRow();
                }
                if (!known[i]) {
                    // Every definition is killed: nothing written before reaches past here.
                    killedAll = true;
                    stamp++;
                    continue;
                }
                if (memory != null && memory.changesFrame(i)) {
                    for (int id : frameIds) {
                        lastStamp[id] = 0;
                        frameKilled[id] = blockStamp;
                    }
                }
                for (int k = 0; k < writtenIds[i].length; k++) {
                    int id = writtenIds[i][k];
                    lastDefinition[id] = definitions[writeStart[i] + k];
                    lastStamp[id] = stamp;
                }
            }
        }
        return reaching.build();
    }
}
