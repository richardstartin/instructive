package instructive.analyse;

import java.util.BitSet;
import java.util.List;

/**
 * The blocks of a method the PC samples show are run: every block, but those of paths the
 * samples show weren't taken. Timer samples can't say a block ran, only that time was spent
 * there, and a short block that ran can have none; what they can show is a choice: at a
 * fork, a successor's own blocks (those only it reaches) with no samples, while a sibling's
 * have some, weren't the way the code went.
 *
 * <p>Along forward edges (retreating edges left out, so a loop's body is one pass), a
 * successor's <em>own</em> blocks are the blocks it reaches that no other successor of the
 * fork does. A successor is <em>not taken</em> when its own blocks have no samples while a
 * sibling's were taken: the sibling's own blocks have samples, or it has none (it goes
 * straight to where the paths join) and what it reaches has samples. Its own blocks are
 * then left out, and so is everything only they lead to. Blocks entered from outside the
 * method's code (an unreachable root, such as a stub) whose code has no samples are left out
 * too, when the method has samples elsewhere. A sampled block is never left out, and without
 * samples nothing is.
 *
 * <p>This is the rule {@link IssueSchedule} greys its arms by (its {@code Arm}s), worked out
 * separately for the whole method rather than for the region a schedule draws, so that the
 * two can change apart.
 */
final class TakenPaths {

    private TakenPaths() {}

    /** The blocks of {@code controlFlow} on paths taken, given each instruction's {@code samples}. */
    static BitSet of(ControlFlowGraph controlFlow, long[] samples) {
        List<ControlFlowGraph.BasicBlock> blocks = controlFlow.blocks();
        int count = blocks.size();
        BitSet taken = new BitSet(count);
        taken.set(0, count);
        long[] blockSamples = new long[count];
        long total = 0;
        for (ControlFlowGraph.BasicBlock block : blocks) {
            for (int i = block.start(); i < block.end(); i++) {
                blockSamples[block.index()] += samples[i];
            }
            total += blockSamples[block.index()];
        }
        if (total == 0) {
            return taken;
        }
        // What each block reaches along forward edges, itself included: in reverse of
        // reverse postorder, every forward successor is done first.
        BitSet[] reach = new BitSet[count];
        int[] order = controlFlow.reversePostorder();
        for (int k = order.length - 1; k >= 0; k--) {
            int b = order[k];
            BitSet reached = new BitSet(count);
            reached.set(b);
            for (int successor : blocks.get(b).successors()) {
                if (!controlFlow.isRetreating(b, successor) && reach[successor] != null) {
                    reached.or(reach[successor]);
                }
            }
            reach[b] = reached;
        }
        // Roots (no forward predecessor) whose code has no samples, and what only they reach.
        BitSet fromSampledRoots = new BitSet(count);
        BitSet fromColdRoots = new BitSet(count);
        for (int b = 0; b < count; b++) {
            if (!isRoot(controlFlow, b)) {
                continue;
            }
            (samples(reach[b], blockSamples) > 0 ? fromSampledRoots : fromColdRoots).or(reach[b]);
        }
        fromColdRoots.andNot(fromSampledRoots);
        taken.andNot(fromColdRoots);
        // At each fork, the successors not taken.
        for (int b = 0; b < count; b++) {
            int[] successors = forwardSuccessors(controlFlow, b);
            if (successors.length < 2) {
                continue;
            }
            BitSet[] own = new BitSet[successors.length];
            long[] ownSamples = new long[successors.length];
            for (int s = 0; s < successors.length; s++) {
                own[s] = (BitSet) reach[successors[s]].clone();
                for (int t = 0; t < successors.length; t++) {
                    if (t != s) {
                        own[s].andNot(reach[successors[t]]);
                    }
                }
                ownSamples[s] = samples(own[s], blockSamples);
            }
            for (int s = 0; s < successors.length; s++) {
                if (ownSamples[s] > 0 || own[s].isEmpty()) {
                    continue;
                }
                for (int t = 0; t < successors.length; t++) {
                    if (t != s && (ownSamples[t] > 0
                            || own[t].isEmpty() && samples(reach[successors[t]], blockSamples) > 0)) {
                        taken.andNot(own[s]);
                        break;
                    }
                }
            }
        }
        return taken;
    }

    private static boolean isRoot(ControlFlowGraph controlFlow, int block) {
        for (int predecessor : controlFlow.blocks().get(block).predecessors()) {
            if (!controlFlow.isRetreating(predecessor, block)) {
                return false;
            }
        }
        return true;
    }

    // The block's distinct successors along forward edges.
    private static int[] forwardSuccessors(ControlFlowGraph controlFlow, int block) {
        int[] successors = controlFlow.blocks().get(block).successors();
        int[] forward = new int[successors.length];
        int n = 0;
        for (int successor : successors) {
            if (controlFlow.isRetreating(block, successor)) {
                continue;
            }
            boolean seen = false;
            for (int k = 0; k < n && !seen; k++) {
                seen = forward[k] == successor;
            }
            if (!seen) {
                forward[n++] = successor;
            }
        }
        return java.util.Arrays.copyOf(forward, n);
    }

    private static long samples(BitSet blocks, long[] blockSamples) {
        long sum = 0;
        for (int b = blocks.nextSetBit(0); b >= 0; b = blocks.nextSetBit(b + 1)) {
            sum += blockSamples[b];
        }
        return sum;
    }
}
