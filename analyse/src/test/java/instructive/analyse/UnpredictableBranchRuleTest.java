package instructive.analyse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import instructive.disassemble.Instruction;
import instructive.disassemble.aarch64.Aarch64Disassembler;
import instructive.disassemble.aarch64.Aarch64RegisterModel;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class UnpredictableBranchRuleTest {

    @Test
    void sveComparesAndPredicatesSetTheFlags() {
        // C2's SVE loops branch on these: whilelt then b.mi, cmpeq then b.ne (String.indexOf),
        // ptest or eors then b.ne (Vector API masks). SVE's floating-point compares don't.
        BranchModel model = Architecture.AARCH64.branches;
        Aarch64Disassembler disassembler = new Aarch64Disassembler();
        for (int word : new int[] {0x25b31540, 0x2550dc00, 0x2411a600, 0x25425e20}) {
            Instruction instruction = disassembler.decode(word, 0);
            assertTrue(model.setsFlags(instruction), instruction::text);
        }
        Instruction floatCompare = disassembler.decode(0x65d25e01, 0);
        assertEquals("fcmge p1.d, p7/z, z16.d, z18.d", floatCompare.text());
        assertFalse(model.setsFlags(floatCompare));
        assertTrue(model.loads(disassembler.decode(0xa541a150, 0)));
    }
    private static final long BASE = Listing.BASE;

    private final Aarch64RegisterModel registers = new Aarch64RegisterModel();

    @Test
    void flagsASwitchOverRandomData() {
        // switch (x & 3) over random values, after a hash of x: C2's decision tree
        // mispredicts, and the samples land on the cases' first instructions.
        Listing method = Listing.load("switch-random.tsv");
        List<UnpredictableBranches> loops = new UnpredictableBranchRule(Architecture.AARCH64.branches).apply(method.code(), registers, method::count);
        assertEquals(1, loops.size(), () -> describe(loops));
        UnpredictableBranches loop = loops.get(0);
        assertEquals(BASE + 0x84, loop.loopHeader());
        assertEquals(93, loop.samples());
        // On the cases' first instructions; not on the tree's own compares and branches.
        assertEquals(47, loop.landingSamples());
        // The decision tree: every branch's condition comes from x & 3, so from data[i].
        assertEquals(List.of("b.ne", "b.ge", "cbnz", "b.eq"),
                loop.branches().stream().map(b -> b.branch().mnemonic()).toList());
        assertTrue(loop.branches().stream().allMatch(b -> b.load().text().equals("ldr w3, [x17, #0x10]")), () -> describe(loops));
        assertEquals("cmp w5, #0x1", loop.branches().get(0).condition().text());
        assertEquals(loop.landingSamples(), loop.branches().stream().mapToLong(UnpredictableBranches.Branch::landingSamples).sum());
    }

    @Test
    void leavesTheSameSwitchOverSortedDataAlone() {
        // The same values grouped by case: the branches predict well, and the samples are
        // on the hash instead (6% landing on the cases, under the 25% threshold).
        Listing method = Listing.load("switch-sorted.tsv");
        assertTrue(new UnpredictableBranchRule(Architecture.AARCH64.branches).apply(method.code(), registers, method::count).isEmpty());
        List<UnpredictableBranches> anyShare = new UnpredictableBranchRule(Architecture.AARCH64.branches, 0.1, 0).apply(method.code(), registers, method::count);
        assertEquals(1, anyShare.size());
        assertEquals(6, anyShare.get(0).landingSamples());
        assertEquals(95, anyShare.get(0).samples());
        // Without samples, the structure alone: the unrolled loop and the loop after it.
        assertEquals(2, new UnpredictableBranchRule(Architecture.AARCH64.branches).apply(method.code(), registers).size());
    }

    @Test
    void flagsAnIfElseChainOverRandomData() {
        // if (x < 1 << 18) ... else if (x < 2 << 18) ... else if (x < 3 << 18) ... else ...,
        // unrolled twice: three compares and branches per element, on data[i] and data[i + 1].
        Listing method = Listing.load("if-else-random.tsv");
        List<UnpredictableBranches> loops = new UnpredictableBranchRule(Architecture.AARCH64.branches).apply(method.code(), registers, method::count);
        assertEquals(1, loops.size(), () -> describe(loops));
        UnpredictableBranches loop = loops.get(0);
        assertEquals(83, loop.samples());
        assertEquals(42, loop.landingSamples());
        assertEquals(6, loop.branches().size(), () -> describe(loops));
        assertEquals(List.of("cmp w12, #0x40, lsl #12", "cmp w12, #0x80, lsl #12", "cmp w12, #0xc0, lsl #12"),
                loop.branches().subList(0, 3).stream().map(b -> b.condition().text()).toList());
        assertEquals(List.of("ldr w12, [x15, #0x10]", "ldr w15, [x15, #0x14]"),
                loop.branches().stream().map(b -> b.load().text()).distinct().toList());
    }

    @Test
    void leavesTheSameChainOverSortedDataAlone() {
        Listing method = Listing.load("if-else-sorted.tsv");
        assertTrue(new UnpredictableBranchRule(Architecture.AARCH64.branches).apply(method.code(), registers, method::count).isEmpty());
        UnpredictableBranches loop = new UnpredictableBranchRule(Architecture.AARCH64.branches, 0.1, 0).apply(method.code(), registers, method::count).get(0);
        assertEquals(3, loop.landingSamples());
        assertEquals(90, loop.samples());
    }

    @Test
    void doesntCountTheChainsOwnCompares() {
        // The sorted chain on JDK 17, where the hash's samples skid onto the chain's
        // compares, which are its branches' targets: 40% of the samples, but 14% on the
        // cases' code.
        Listing method = Listing.load("if-else-sorted-jdk17.tsv");
        assertTrue(new UnpredictableBranchRule(Architecture.AARCH64.branches).apply(method.code(), registers, method::count).isEmpty());
        UnpredictableBranches loop = new UnpredictableBranchRule(Architecture.AARCH64.branches, 0.1, 0).apply(method.code(), registers, method::count).get(0);
        assertEquals(14, loop.landingSamples());
        assertEquals(100, loop.samples());
    }

    @Test
    void flagsAHotLoopHoldingAColdNestedLoop() {
        // A Snappy decoder's fast loop (+0x3ec, 2137 of 2139 samples) branches on each
        // element's tag type, loaded from the input: literal or copy. A cold loop (+0x2fc,
        // 18 samples) is nested in it, so it isn't innermost, and the branch was missed.
        Listing method = Listing.load("snappy-decode.tsv");
        List<UnpredictableBranches> loops = new UnpredictableBranchRule(Architecture.AARCH64.branches).apply(method.code(), registers, method::count);
        assertEquals(1, loops.size(), () -> describe(loops));
        UnpredictableBranches loop = loops.get(0);
        assertEquals(BASE + 0x3ec, loop.loopHeader());
        assertEquals(2137, loop.samples());
        // Not +0x564's range check: it branches to an uncommon trap, which leaves the loop.
        assertEquals(687, loop.landingSamples());
        UnpredictableBranches.Branch tagType = loop.branches().stream()
                .filter(b -> b.branch().address() == BASE + 0x414).findFirst().orElseThrow();
        assertEquals("cbnz w2, 0x148c", tagType.branch().text());
        assertEquals("ldr w0, [x1, #0x10]", tagType.load().text());
        // The copy path's first instruction: 512 samples, 24% of the loop's.
        assertEquals(512, tagType.landingSamples());
        // The nested loop's branches are its own, not the outer loop's.
        ControlFlowGraph controlFlow = ControlFlowGraph.of(method.code());
        assertTrue(loop.branches().stream().allMatch(b -> controlFlow.loops().get(controlFlow.innermostLoop(
                controlFlow.blockOf(controlFlow.instructions().indexOf(b.branch())))).header()
                == controlFlow.blockOf(controlFlow.instructions().indexOf(method.at(0x3ec)))), () -> describe(loops));
    }

    @Test
    void flagsTheSwitchOnJdk17() {
        // The lowest share measured over random data: 36 of 98.
        Listing method = Listing.load("switch-random-jdk17.tsv");
        List<UnpredictableBranches> loops = new UnpredictableBranchRule(Architecture.AARCH64.branches).apply(method.code(), registers, method::count);
        assertEquals(1, loops.size(), () -> describe(loops));
        assertEquals(36, loops.get(0).landingSamples());
        assertEquals(98, loops.get(0).samples());
    }

    @Test
    void missesTheSwitchOnACpuThatBlamesTheHash() {
        // The same switch over random data on a GitHub Actions arm64 runner: that CPU puts
        // the samples on the hash (42% on its first eor) rather than on the cases, so 19%
        // land on them and the loop isn't reported. The threshold is calibrated on M2
        // cores; this records that it doesn't carry over to every CPU.
        Listing method = Listing.load("switch-random-ci.tsv");
        assertTrue(new UnpredictableBranchRule(Architecture.AARCH64.branches).apply(method.code(), registers, method::count).isEmpty());
        UnpredictableBranches loop = new UnpredictableBranchRule(Architecture.AARCH64.branches, 0.1, 0).apply(method.code(), registers, method::count).get(0);
        assertEquals(19, loop.landingSamples());
        assertEquals(99, loop.samples());
        // The structure is found all the same: the decision tree, all on data[i].
        assertEquals(List.of("b.ne", "b.ge", "cbnz", "b.eq"), loop.branches().stream().map(b -> b.branch().mnemonic()).toList());
        assertTrue(loop.branches().stream().allMatch(b -> b.load().text().equals("ldr w12, [x12, #0x10]")));
    }

    @Test
    void flagsATwoWayIfElse() {
        // if (x < 1 << 19) a += x; else a -= x: C2 keeps the branch, 50/50 on random data.
        Listing method = Listing.load("if-else-two-way.tsv");
        List<UnpredictableBranches> loops = new UnpredictableBranchRule(Architecture.AARCH64.branches).apply(method.code(), registers, method::count);
        assertEquals(1, loops.size(), () -> describe(loops));
        assertEquals(48, loops.get(0).landingSamples());
        assertEquals(88, loops.get(0).samples());
        assertEquals(List.of("b.lt", "b.lt"), loops.get(0).branches().stream().map(b -> b.branch().mnemonic()).toList());
    }

    @Test
    void leavesAConditionalSelectAlone() {
        // a += x < 1 << 19 ? x : -x compiles to csel: nothing to mispredict.
        Listing method = Listing.load("ternary.tsv");
        assertTrue(method.code().stream().anyMatch(i -> i.mnemonic().equals("csel")));
        assertTrue(new UnpredictableBranchRule(Architecture.AARCH64.branches).apply(method.code(), registers).isEmpty());
    }

    @Test
    void ignoresBranchesThatLeaveTheLoopOrDontDependOnData() {
        // Range and null checks branching to traps and throws, loop exits, counters.
        for (String listing : List.of("linked-list-sum.tsv", "array-list-sum.tsv", "add.tsv", "add-sve.tsv", "sum.tsv",
                "sum-boxes-after-null.tsv", "sum-range-after-overflow.tsv", "sum-with-call-in-condition.tsv")) {
            assertTrue(new UnpredictableBranchRule(Architecture.AARCH64.branches).apply(Listing.load(listing).code(), registers).isEmpty(), listing);
        }
        assertTrue(new UnpredictableBranchRule(Architecture.AARCH64.branches).apply(Listing.decode(LongDependencyChainRuleTest.HASH_LOOP), registers).isEmpty());
    }

    // x86-64, under Rosetta on an Apple M2: the same kernels, with the same thresholds.

    @Test
    void flagsASwitchOverRandomDataOnX86() {
        Listing method = Architecture.X86.load("switch-random.tsv");
        List<UnpredictableBranches> loops = x86().apply(method.code(), Architecture.X86.registers, method::count);
        assertEquals(1, loops.size(), () -> describe(loops));
        UnpredictableBranches loop = loops.get(0);
        assertEquals(BASE + 0x86, loop.loopHeader());
        assertEquals(99, loop.samples());
        assertEquals(48, loop.landingSamples());
        // The decision tree, cmp or test of x & 3, then jcc.
        assertEquals(List.of("jne", "jge", "jne", "je"), loop.branches().stream().map(b -> b.branch().mnemonic()).toList());
        assertEquals(List.of("cmp r9d, 0x1", "cmp r9d, 0x1", "test r9d, r9d", "cmp r9d, 0x2"),
                loop.branches().stream().map(b -> b.condition().text()).toList());
        assertTrue(loop.branches().stream().allMatch(b -> b.load().text().equals("mov ecx, dword ptr [rsi + 4*r10 + 0x10]")),
                () -> describe(loops));
    }

    @Test
    void leavesTheSameSwitchOverSortedDataAloneOnX86() {
        Listing method = Architecture.X86.load("switch-sorted.tsv");
        assertTrue(x86().apply(method.code(), Architecture.X86.registers, method::count).isEmpty());
        UnpredictableBranches loop = new UnpredictableBranchRule(Architecture.X86.branches, 0.1, 0)
                .apply(method.code(), Architecture.X86.registers, method::count).get(0);
        assertEquals(11, loop.landingSamples());
        assertEquals(99, loop.samples());
    }

    @Test
    void flagsAnIfElseChainOverRandomDataOnX86() {
        // Unrolled twice: three compares with immediates and branches per element.
        Listing method = Architecture.X86.load("if-else-random.tsv");
        List<UnpredictableBranches> loops = x86().apply(method.code(), Architecture.X86.registers, method::count);
        assertEquals(1, loops.size(), () -> describe(loops));
        assertEquals(65, loops.get(0).landingSamples());
        assertEquals(100, loops.get(0).samples());
        assertEquals(6, loops.get(0).branches().size(), () -> describe(loops));
        assertEquals(List.of("mov ecx, dword ptr [rsi + 4*r9 + 0x10]", "mov ecx, dword ptr [rsi + 4*r9 + 0x14]"),
                loops.get(0).branches().stream().map(b -> b.load().text()).distinct().toList());
        Listing sorted = Architecture.X86.load("if-else-sorted.tsv");
        assertTrue(x86().apply(sorted.code(), Architecture.X86.registers, sorted::count).isEmpty());
        assertEquals(0, new UnpredictableBranchRule(Architecture.X86.branches, 0.1, 0)
                .apply(sorted.code(), Architecture.X86.registers, sorted::count).get(0).landingSamples());
    }

    @Test
    void flagsATwoWayIfElseOnX86() {
        Listing method = Architecture.X86.load("if-else-two-way.tsv");
        List<UnpredictableBranches> loops = x86().apply(method.code(), Architecture.X86.registers, method::count);
        assertEquals(1, loops.size(), () -> describe(loops));
        assertEquals(73, loops.get(0).landingSamples());
        assertEquals(99, loops.get(0).samples());
        assertEquals(List.of("jl", "jl"), loops.get(0).branches().stream().map(b -> b.branch().mnemonic()).toList());
    }

    @Test
    void flagsATernaryOnlyWhereItIsABranchOnX86() {
        // cmovl on JDK 25; on JDK 21 a branch, which mispredicts, as on AArch64.
        Listing select = Architecture.X86.load("ternary.tsv");
        assertTrue(select.code().stream().anyMatch(i -> i.mnemonic().equals("cmovl")));
        assertTrue(x86().apply(select.code(), Architecture.X86.registers).isEmpty());
        Listing branch = Architecture.X86.load("ternary-jdk21.tsv");
        List<UnpredictableBranches> loops = x86().apply(branch.code(), Architecture.X86.registers, branch::count);
        assertEquals(1, loops.size(), () -> describe(loops));
        assertEquals(77, loops.get(0).landingSamples());
        assertEquals(98, loops.get(0).samples());
    }

    @Test
    void ignoresBranchesThatLeaveTheLoopOrDontDependOnDataOnX86() {
        for (String listing : List.of("linked-list-sum.tsv", "array-list-sum.tsv", "add.tsv", "sum.tsv", "sum-boxes-after-null.tsv",
                "sum-range-after-overflow.tsv", "sum-with-call-in-condition.tsv")) {
            assertTrue(x86().apply(Architecture.X86.load(listing).code(), Architecture.X86.registers).isEmpty(), listing);
        }
    }

    private static UnpredictableBranchRule x86() {
        return new UnpredictableBranchRule(Architecture.X86.branches);
    }

    private static String describe(List<UnpredictableBranches> loops) {
        return loops.stream()
                .map(loop -> String.format("+0x%x %d/%d: %s", loop.loopHeader() - BASE, loop.landingSamples(), loop.samples(),
                        loop.branches().stream().map(b -> b.branch().text() + " <- " + b.condition().text() + " <- " + b.load().text())
                                .collect(Collectors.joining("; "))))
                .collect(Collectors.joining("\n"));
    }
}
