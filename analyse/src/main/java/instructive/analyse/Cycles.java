package instructive.analyse;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;

/**
 * Cycles in a control flow graph that may not be natural loops: entered at more than one
 * place, as when C2 enters a rotated loop in its middle and another path enters it too.
 * (While uncommon traps' calls fell through, they joined unrelated paths into cycles of
 * most of a method; {@link CallEffects#isUncommonTrap} ends their paths.)
 */
final class Cycles {

    private Cycles() {}

    // The control flow graph's strongly connected components with a cycle, as sets of
    // instruction indexes (Tarjan's algorithm, iteratively).
    static List<BitSet> of(ControlFlowGraph controlFlow) {
        List<ControlFlowGraph.BasicBlock> blocks = controlFlow.blocks();
        int n = blocks.size();
        int[] index = new int[n];
        int[] low = new int[n];
        boolean[] onStack = new boolean[n];
        Arrays.fill(index, -1);
        // Tarjan's stack of blocks: each is on it at most once.
        int[] stack = new int[Math.max(1, n)];
        int stacked = 0;
        List<BitSet> cycles = new ArrayList<>();
        int counter = 0;
        for (int root = 0; root < n; root++) {
            if (index[root] >= 0) {
                continue;
            }
            ArrayDeque<int[]> work = new ArrayDeque<>();
            work.push(new int[] {root, 0});
            index[root] = low[root] = counter++;
            stack[stacked++] = root;
            onStack[root] = true;
            while (!work.isEmpty()) {
                int[] frame = work.peek();
                int block = frame[0];
                int[] successors = blocks.get(block).successors();
                if (frame[1] < successors.length) {
                    int successor = successors[frame[1]++];
                    if (index[successor] < 0) {
                        index[successor] = low[successor] = counter++;
                        stack[stacked++] = successor;
                        onStack[successor] = true;
                        work.push(new int[] {successor, 0});
                    } else if (onStack[successor]) {
                        low[block] = Math.min(low[block], index[successor]);
                    }
                    continue;
                }
                work.pop();
                if (!work.isEmpty()) {
                    int parent = work.peek()[0];
                    low[parent] = Math.min(low[parent], low[block]);
                }
                if (low[block] == index[block]) {
                    // The component: the stack's blocks down to this one.
                    int bottom = stacked;
                    do {
                        onStack[stack[--bottom]] = false;
                    } while (stack[bottom] != block);
                    boolean cyclic = stacked - bottom > 1 || blocks.get(block).hasSuccessor(block);
                    if (cyclic) {
                        BitSet instructions = new BitSet();
                        for (int k = stacked - 1; k >= bottom; k--) {
                            instructions.set(blocks.get(stack[k]).start(), blocks.get(stack[k]).end());
                        }
                        cycles.add(instructions);
                    }
                    stacked = bottom;
                }
            }
        }
        return cycles;
    }

    // The address of a cycle's entry: its first block, by address, entered from outside it.
    static long entry(ControlFlowGraph controlFlow, BitSet cycle) {
        for (int i = cycle.nextSetBit(0); i >= 0; i = cycle.nextSetBit(i + 1)) {
            ControlFlowGraph.BasicBlock block = controlFlow.blocks().get(controlFlow.blockOf(i));
            if (block.start() == i) {
                for (int predecessor : block.predecessors()) {
                    if (!cycle.get(controlFlow.blocks().get(predecessor).start())) {
                        return controlFlow.instructions().get(i).address();
                    }
                }
            }
        }
        return controlFlow.instructions().get(cycle.nextSetBit(0)).address();
    }

}
