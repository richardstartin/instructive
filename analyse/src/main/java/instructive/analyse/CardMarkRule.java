package instructive.analyse;

import instructive.analyse.CardMarkModel.Add;
import instructive.analyse.CardMarkModel.CardCheck;
import instructive.analyse.CardMarkModel.CardIndex;
import instructive.analyse.CardMarkModel.CardStore;
import instructive.analyse.CardMarkModel.Operation;
import instructive.disassemble.Instruction;
import instructive.disassemble.RegisterModel;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.ToLongFunction;

/**
 * Flags hot loops containing the Serial and Parallel collectors' card-marking store
 * barrier: after each reference store, a zero byte stored to the card table at the
 * store's address shifted right by the card shift, plus the table's base. G1, ZGC and
 * Shenandoah barriers aren't recognised.
 *
 * <p>A card mark is a byte store of zero (the {@link CardMarkModel} says which
 * instructions are which) whose address comes, through adds and moves, from a
 * {@link CardIndex card index}: a right shift by 7 to 10. The value shifted has to be the
 * address of a reference store in the loop, traced the same way, so the barrier is tied to
 * the store it follows. With {@code -XX:+UseCondCardMark} the card is loaded and checked
 * first; a byte load from the same card makes the mark {@link CardMarkInLoop.CardMark#conditional()
 * conditional}; G1's post-barrier, which compares the card with its young value (2) and
 * dirties it on a slow path, isn't reported. Values are traced within the loop, across its back edge too, accepting
 * the candidate definition of the needed shape where the control flow graph's uncommon
 * trap edges add others.
 *
 * <p>Each card mark belongs to the smallest natural loop containing it, or to the cycle
 * containing it if none does, and a loop is reported if it has at least
 * {@code minimumShare} of the method's samples, or always without samples. Each mark has
 * the samples on its instructions and on the instruction after each. They show what an
 * uncontended barrier costs, not a contended one: when threads share a line of the card
 * table, each card store waits in the store buffer for the line, and the stall is sampled
 * further on. In Docker on an Apple M2 (Linux AArch64), four threads storing into slices
 * of an array 1 KiB apart took 11 ns a store against 1.6 ns 128 KiB apart, while the card
 * stores' share of the samples fell from about 20% to 3%, the rest landing on the loads
 * and compares at the top of the next iteration. So the samples locate the loop, and the
 * barrier in it explains them only as a candidate. How much sharing costs depends on the
 * machine: macOS on the same cores and GitHub Actions runners didn't slow down with two
 * threads at all.
 *
 * <p>Findings come hottest loop first, then by the samples on their barriers.
 */
public final class CardMarkRule {

    /** The default share of the method's samples a loop needs before it is reported. */
    public static final double DEFAULT_MINIMUM_SHARE = 0.1;

    private final CardMarkModel model;
    private final double minimumShare;

    public CardMarkRule(CardMarkModel model) {
        this(model, DEFAULT_MINIMUM_SHARE);
    }

    public CardMarkRule(CardMarkModel model, double minimumShare) {
        if (!(minimumShare >= 0 && minimumShare <= 1)) {
            throw new IllegalArgumentException("minimum share not in [0, 1]: " + minimumShare);
        }
        this.model = Objects.requireNonNull(model);
        this.minimumShare = minimumShare;
    }

    /** Every loop in {@code instructions} with card marks, ignoring samples. */
    public List<CardMarkInLoop> apply(List<Instruction> instructions, RegisterModel registers) {
        return apply(instructions, registers, instruction -> 0);
    }

    /** The hot loops in {@code instructions}, which must be in address order, with card marks. */
    public List<CardMarkInLoop> apply(
            List<Instruction> instructions, RegisterModel registers, ToLongFunction<Instruction> sampleCount) {
        return apply(MethodGraphs.of(instructions, registers), sampleCount);
    }

    /** As {@link #apply(List, RegisterModel, ToLongFunction)}, on graphs shared with other rules. */
    public List<CardMarkInLoop> apply(MethodGraphs graphs, ToLongFunction<Instruction> sampleCount) {
        List<Instruction> instructions = graphs.code();
        ControlFlowGraph controlFlow = graphs.controlFlow();
        DependencyGraph graph = graphs.dependencies();
        List<Instruction> code = controlFlow.instructions();
        long[] samples = new long[code.size()];
        long total = 0;
        CardRegions cards = graphs.cardRegions(model);
        Operation[] described = cards.described();
        for (int i = 0; i < code.size(); i++) {
            samples[i] = sampleCount.applyAsLong(code.get(i));
            total += samples[i];
        }
        List<ControlFlowGraph.Loop> loops = controlFlow.loops();
        List<BitSet> bodies = graphs.loopBodies();
        List<BitSet> cycles = graphs.cycles();

        // Each card mark in the smallest natural loop containing it, or else the cycle.
        Map<BitSet, List<CardMarkInLoop.CardMark>> byLoop = new LinkedHashMap<>();
        Map<BitSet, Long> headers = new LinkedHashMap<>();
        for (int i = 0; i < code.size(); i++) {
            if (!(described[i] instanceof CardStore)) {
                continue;
            }
            List<BitSet> regions = new ArrayList<>();
            List<Long> regionHeaders = new ArrayList<>();
            int loop = graphs.smallestLoop(i);
            if (loop >= 0) {
                regions.add(bodies.get(loop));
                regionHeaders.add(code.get(controlFlow.blocks().get(loops.get(loop).header()).start()).address());
            }
            for (BitSet cycle : cycles) {
                if (cycle.get(i) && (loop < 0 || !cycle.equals(bodies.get(loop)))) {
                    regions.add(cycle);
                    regionHeaders.add(Cycles.entry(controlFlow, cycle));
                }
            }
            for (int region = 0; region < regions.size(); region++) {
                CardMarkInLoop.CardMark mark = new Tracer(graph, described, cards.roots(regions.get(region))).mark(i, samples);
                if (mark != null) {
                    byLoop.computeIfAbsent(regions.get(region), r -> new ArrayList<>()).add(mark);
                    headers.put(regions.get(region), regionHeaders.get(region));
                    break;
                }
            }
        }

        List<CardMarkInLoop> findings = new ArrayList<>();
        for (Map.Entry<BitSet, List<CardMarkInLoop.CardMark>> entry : byLoop.entrySet()) {
            BitSet body = entry.getKey();
            long loopSamples = body.stream().mapToLong(i -> samples[i]).sum();
            if (total > 0 && loopSamples < minimumShare * total) {
                continue;
            }
            findings.add(new CardMarkInLoop(headers.get(body), body.stream().mapToObj(code::get).toList(), loopSamples,
                    entry.getValue()));
        }
        findings.sort(Comparator.comparingLong(CardMarkInLoop::samples).reversed()
                .thenComparing(Comparator.comparingLong(CardMarkInLoop::barrierSamples).reversed())
                .thenComparingLong(CardMarkInLoop::header));
        return findings;
    }

    // Traces values within one loop's body, through adds and moves.
    private static final class Tracer {
        final DependencyGraph graph;
        final Operation[] described;
        final CardRoots roots;

        Tracer(DependencyGraph graph, Operation[] described, CardRoots roots) {
            this.graph = graph;
            this.described = described;
            this.roots = roots;
        }

        // The card mark whose card store is `dirty`, or null if it isn't one.
        CardMarkInLoop.CardMark mark(int dirty, long[] samples) {
            CardStore store = (CardStore) operation(dirty);
            // The card's address: the table's base plus the card index.
            CardRoots.RootPaths address = roots.withPaths(dirty, store.address());
            int found = -1;
            for (int k = 0; k < address.size(); k++) {
                if (operation(address.root(k)) instanceof CardIndex) {
                    if (found >= 0) {
                        return null;
                    }
                    found = k;
                }
            }
            if (found < 0) {
                return null;
            }
            int index = address.root(found);
            BitSet barrier = (BitSet) address.path(found).clone();
            barrier.set(index);
            barrier.set(dirty);
            // The reference store the barrier follows: its address and the shifted value
            // come from the same instructions.
            CardRoots.Roots shifted = roots.of(index, ((CardIndex) operation(index)).source());
            // The nearest, the first of equals: looked up by the shifted value's roots.
            int referenceStore = -1;
            BitSet stores = roots.storesAddressedFrom(shifted);
            for (int i = stores.nextSetBit(0); i >= 0; i = stores.nextSetBit(i + 1)) {
                if (i == dirty || operation(i) instanceof CardStore) {
                    continue;
                }
                if (referenceStore < 0 || distance(i, index) < distance(referenceStore, index)) {
                    referenceStore = i;
                }
            }
            if (referenceStore < 0) {
                return null;
            }
            // With -XX:+UseCondCardMark, a load of the same card, compared with 0 (dirty).
            // G1 compares it with 2 (young) and dirties it on a slow path: not this barrier.
            // Every check looked up by the card index counts, not just the first; the first
            // compared with 0 is the mark's.
            InstructionsByRoot checks = roots.cardChecksAddressedFrom(index);
            int check = -1;
            for (int k = checks.start(index), end = checks.end(index); k < end; k++) {
                int candidate = checks.instruction(k);
                CardCheck load = (CardCheck) operation(candidate);
                if (load.comparedWith().isPresent() && load.comparedWith().getAsLong() != 0
                        || roots.comparedWithNonZero(candidate)) {
                    return null;
                }
                if (check < 0) {
                    check = candidate;
                }
            }
            if (check >= 0) {
                barrier.set(check);
            }
            BitSet counted = new BitSet();
            for (int i = barrier.nextSetBit(0); i >= 0; i = barrier.nextSetBit(i + 1)) {
                counted.set(i, i + 2);
            }
            long barrierSamples = counted.stream().filter(i -> i < samples.length).mapToLong(i -> samples[i]).sum();
            return new CardMarkInLoop.CardMark(graph.instruction(referenceStore), graph.instruction(index),
                    check < 0 ? Optional.empty() : Optional.of(graph.instruction(check)), graph.instruction(dirty),
                    barrier.stream().mapToObj(graph::instruction).toList(), barrierSamples);
        }

        // How far apart two instructions are, in instructions.
        private static int distance(int a, int b) {
            return Math.abs(a - b);
        }

        // An instruction's operation, or null if `root` is an invariant register.
        private Operation operation(int root) {
            return CardRoots.isInstruction(root) ? described[root] : null;
        }
    }
}
