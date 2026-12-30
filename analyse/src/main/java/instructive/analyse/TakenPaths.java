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
        int words = (count + 63) >>> 6;
        // Only whether a set of blocks has samples matters, never how many: the sampled
        // blocks as a bit row, so each question is a few word operations.
        long[] sampled = new long[words];
        boolean any = false;
        for (ControlFlowGraph.BasicBlock block : blocks) {
            for (int i = block.start(); i < block.end(); i++) {
                if (samples[i] != 0) {
                    sampled[block.index() >>> 6] |= 1L << block.index();
                    any = true;
                    break;
                }
            }
        }
        BitSet taken = new BitSet(count);
        taken.set(0, count);
        if (!any) {
            return taken;
        }
        // What each block reaches along forward edges, itself included, as rows of one bit
        // matrix: in reverse of reverse postorder, every forward successor is done first.
        long[] reach = new long[count * words];
        boolean[] reachesSamples = new boolean[count];
        int[] order = controlFlow.reversePostorder();
        for (int k = order.length - 1; k >= 0; k--) {
            int b = order[k];
            int row = b * words;
            reach[row + (b >>> 6)] |= 1L << b;
            boolean reaches = (sampled[b >>> 6] & 1L << b) != 0;
            for (int successor : blocks.get(b).successors()) {
                if (!controlFlow.isRetreating(b, successor)) {
                    int from = successor * words;
                    for (int w = 0; w < words; w++) {
                        reach[row + w] |= reach[from + w];
                    }
                    reaches |= reachesSamples[successor];
                }
            }
            reachesSamples[b] = reaches;
        }
        long[] left = new long[words];
        // Roots (no forward predecessor) whose code has no samples, and what only they reach.
        long[] fromSampledRoots = new long[words];
        long[] fromColdRoots = new long[words];
        for (int b = 0; b < count; b++) {
            if (isRoot(controlFlow, b)) {
                or(reachesSamples[b] ? fromSampledRoots : fromColdRoots, reach, b * words, words);
            }
        }
        for (int w = 0; w < words; w++) {
            left[w] = fromColdRoots[w] & ~fromSampledRoots[w];
        }
        // At each fork, the successors not taken. A successor's own blocks (those it reaches
        // and no sibling does) are none exactly when a sibling reaches it: it reaches itself,
        // and what a sibling reaches, everything it reaches is reached by too.
        for (int b = 0; b < count; b++) {
            int[] successors = forwardSuccessors(controlFlow, b);
            if (successors.length < 2) {
                continue;
            }
            boolean[] ownless = new boolean[successors.length];
            boolean[] ownSampled = new boolean[successors.length];
            for (int s = 0; s < successors.length; s++) {
                int successor = successors[s];
                for (int t = 0; t < successors.length && !ownless[s]; t++) {
                    ownless[s] = t != s && (reach[successors[t] * words + (successor >>> 6)] & 1L << successor) != 0;
                }
                if (!ownless[s]) {
                    ownSampled[s] = own(reach, words, successors, s, sampled, null);
                }
            }
            for (int s = 0; s < successors.length; s++) {
                if (ownSampled[s] || ownless[s]) {
                    continue;
                }
                for (int t = 0; t < successors.length; t++) {
                    if (t != s && (ownSampled[t] || ownless[t] && reachesSamples[successors[t]])) {
                        own(reach, words, successors, s, null, left);
                        break;
                    }
                }
            }
        }
        taken.andNot(BitSet.valueOf(left));
        return taken;
    }

    /**
     * The own blocks of {@code successors[s]}, what it reaches and none of the others does:
     * whether any is in {@code mask}, or with {@code into}, added to it (then false).
     */
    private static boolean own(long[] reach, int words, int[] successors, int s, long[] mask, long[] into) {
        int row = successors[s] * words;
        for (int w = 0; w < words; w++) {
            long bits = reach[row + w];
            if (mask != null) {
                bits &= mask[w];
            }
            for (int t = 0; t < successors.length && bits != 0; t++) {
                if (t != s) {
                    bits &= ~reach[successors[t] * words + w];
                }
            }
            if (into != null) {
                into[w] |= bits;
            } else if (bits != 0) {
                return true;
            }
        }
        return false;
    }

    private static void or(long[] into, long[] matrix, int row, int words) {
        for (int w = 0; w < words; w++) {
            into[w] |= matrix[row + w];
        }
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
}
