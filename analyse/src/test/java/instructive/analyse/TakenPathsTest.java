package instructive.analyse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import instructive.disassemble.Instruction;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class TakenPathsTest {

    // An if/else whose else arm makes the longer chain:
    //
    //   +0x0   add x1, x0, #0x1
    //   +0x4   add x2, x1, #0x1
    //   +0x8   cbz x9, +0x18
    //   +0xc   add x3, x2, #0x1     the arm taken
    //   +0x10  add x4, x3, #0x1
    //   +0x14  b +0x24
    //   +0x18  add x3, x2, #0x2     the other arm
    //   +0x1c  add x4, x3, #0x2
    //   +0x20  add x4, x4, #0x2
    //   +0x24  add x5, x4, #0x1     the join
    //   +0x28  ret
    private static final List<Instruction> IF_ELSE = Listing.decode("01 04 00 91", "22 04 00 91", "89 00 00 b4",
            "43 04 00 91", "64 04 00 91", "04 00 00 14", "43 08 00 91", "64 08 00 91", "84 08 00 91",
            "85 04 00 91", "c0 03 5f d6");

    // A value overwritten on the arm taken: the join's use of x1 depends on +0x4 only by
    // way of the other arm.
    //
    //   +0x0   add x1, x0, #0x1
    //   +0x4   add x1, x1, #0x1
    //   +0x8   cbz x9, +0x14
    //   +0xc   mov x1, #0x5         the arm taken
    //   +0x10  b +0x18
    //   +0x14  nop                  the other arm
    //   +0x18  add x2, x1, #0x1     the join
    //   +0x1c  add x3, x2, #0x1
    //   +0x20  ret
    private static final List<Instruction> OVERWRITTEN = Listing.decode("01 04 00 91", "21 04 00 91",
            "69 00 00 b4", "a1 00 80 d2", "02 00 00 14", "1f 20 03 d5", "22 04 00 91", "43 04 00 91",
            "c0 03 5f d6");

    @Test
    void anArmWithoutSamplesIsntTakenWhenItsSiblingHasThem() {
        ControlFlowGraph controlFlow = ControlFlowGraph.of(IF_ELSE);
        BitSet taken = TakenPaths.of(controlFlow, samples(IF_ELSE, Map.of(0xc, 5L)));
        assertTrue(taken.get(block(controlFlow, 0xc)));
        assertFalse(taken.get(block(controlFlow, 0x18)), taken.toString());
        assertTrue(taken.get(block(controlFlow, 0x0)));
        assertTrue(taken.get(block(controlFlow, 0x24)));
    }

    // Without samples on either arm, either may have run: both are kept, even when the code
    // after them has samples. Without samples at all, everything is.
    @Test
    void armsWithoutSamplesAreKeptWhenNoSiblingHasAny() {
        ControlFlowGraph controlFlow = ControlFlowGraph.of(IF_ELSE);
        assertEquals(controlFlow.blocks().size(),
                TakenPaths.of(controlFlow, samples(IF_ELSE, Map.of(0x24, 5L))).cardinality());
        assertEquals(controlFlow.blocks().size(), TakenPaths.of(controlFlow, new long[IF_ELSE.size()]).cardinality());
    }

    // An if without an else: the branch straight to the join is taken when the code after the
    // join has samples and the arm has none.
    @Test
    void anArmIsntTakenWhenItsSiblingGoesStraightToSampledCode() {
        // cbz x9, +0xc; add x1, x1, #1; add x2, x1, #1; ret
        List<Instruction> code = Listing.decode("49 00 00 b4", "21 04 00 91", "22 04 00 91", "c0 03 5f d6");
        ControlFlowGraph controlFlow = ControlFlowGraph.of(code);
        BitSet taken = TakenPaths.of(controlFlow, samples(code, Map.of(0x8, 3L)));
        assertFalse(taken.get(block(controlFlow, 0x4)), taken.toString());
        assertTrue(taken.get(block(controlFlow, 0x8)));
    }

    // Chains follow the arm taken, not the longer one that didn't run.
    @Test
    void chainsFollowTheArmTaken() {
        LongDependencyChainRule rule = new LongDependencyChainRule(5, 8);
        List<DependencyChain> unsampled = rule.apply(IF_ELSE, Architecture.AARCH64.registers);
        assertEquals(1, unsampled.size(), unsampled::toString);
        assertEquals(List.of(0x0, 0x4, 0x18, 0x1c, 0x20, 0x24), offsets(unsampled.get(0)));

        long[] counts = samples(IF_ELSE, Map.of(0xc, 5L));
        List<DependencyChain> sampled = rule.apply(IF_ELSE, Architecture.AARCH64.registers,
                instruction -> counts[IF_ELSE.indexOf(instruction)]);
        assertEquals(1, sampled.size(), sampled::toString);
        assertEquals(List.of(0x0, 0x4, 0xc, 0x10, 0x24), offsets(sampled.get(0)));
    }

    // A dependency that reaches only through the arm not taken isn't on a chain, though both
    // of its instructions ran.
    @Test
    void chainsDontTakeDependenciesThatReachOnlyThroughAnArmNotTaken() {
        LongDependencyChainRule rule = new LongDependencyChainRule(4, 8);
        List<DependencyChain> unsampled = rule.apply(OVERWRITTEN, Architecture.AARCH64.registers);
        assertEquals(1, unsampled.size(), unsampled::toString);
        assertEquals(List.of(0x0, 0x4, 0x18, 0x1c), offsets(unsampled.get(0)));

        long[] counts = samples(OVERWRITTEN, Map.of(0xc, 5L));
        assertEquals(List.of(), rule.apply(OVERWRITTEN, Architecture.AARCH64.registers,
                instruction -> counts[OVERWRITTEN.indexOf(instruction)]));
    }

    private static long[] samples(List<Instruction> code, Map<Integer, Long> byOffset) {
        long[] samples = new long[code.size()];
        for (int i = 0; i < code.size(); i++) {
            samples[i] = byOffset.getOrDefault((int) (code.get(i).address() - Listing.BASE), 0L);
        }
        return samples;
    }

    private static List<Integer> offsets(DependencyChain chain) {
        return chain.instructions().stream().map(i -> (int) (i.address() - Listing.BASE)).toList();
    }

    private static int block(ControlFlowGraph controlFlow, int offset) {
        return controlFlow.blockOf(controlFlow.indexOfAddress(Listing.BASE + offset));
    }
}
