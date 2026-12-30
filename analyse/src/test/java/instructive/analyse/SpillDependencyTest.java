package instructive.analyse;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import instructive.disassemble.Instruction;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class SpillDependencyTest {

    @ParameterizedTest
    @EnumSource(Architecture.class)
    void doesNotFollowASpilledIndexAcrossACallToTheNextLoad(Architecture arch) {
        // C2 spills the updated input position across an arraycopy call in a Snappy decoder.
        // Another slot is written between spill and reload. There is no recognised loop.
        List<Instruction> code = arch == Architecture.AARCH64
                ? Listing.decode("01 04 00 11",  // add w1, w0, #1
                        "e1 17 00 b9",           // str w1, [sp, #0x14]
                        "40 01 3f d6",           // blr x10
                        "e2 13 00 b9",           // str w2, [sp, #0x10]
                        "e3 17 40 b9",           // ldr w3, [sp, #0x14]
                        "85 68 63 f8")           // ldr x5, [x4, x3]
                : Listing.decode(arch.disassembler,
                        "83 c1 01",              // add ecx, 1
                        "89 4c 24 14",           // mov [rsp + 0x14], ecx
                        "41 ff d2",              // call r10
                        "89 54 24 10",           // mov [rsp + 0x10], edx
                        "8b 6c 24 14",           // mov ebp, [rsp + 0x14]
                        "4c 8b 14 2f");          // mov r10, [rdi + rbp]
        MethodGraphs graphs = MethodGraphs.of(code, arch.registers);
        assertTrue(graphs.controlFlow().loops().isEmpty());
        assertArrayEquals(new int[0], graphs.dependencies().memoryDependencies(4));
        // A spill and its reload are the register allocator's: the reload depends on no store,
        // and the graph's chain into the next load starts at the reload. Nor do the chains
        // along taken paths follow it, across the call.
        for (boolean indexed : List.of(false, true)) {
            DependencyGraph graph = graphs.memoryDependencies(indexed);
            assertArrayEquals(new int[0], graph.memoryDependencies(4));
            assertArrayEquals(graphs.dependencies().dependencies(4), graph.dependencies(4));
            assertEquals(List.of(4, 5), graph.longestChainEndingAt(5));
        }
        assertEquals(List.of(), new LongDependencyChainRule(4, 8).apply(graphs, i -> 1));
    }

    // The same spill without the call: C2 out of registers. The value is still on its chain,
    // and the reload waits for the store to be forwarded, so the rule's chain follows it from
    // the add through the spill and reload into the load; the graph's dependencies don't.
    @ParameterizedTest
    @EnumSource(Architecture.class)
    void chainsFollowASpillWithNoCallBeforeItsReload(Architecture arch) {
        List<Instruction> code = arch == Architecture.AARCH64
                ? Listing.decode("01 04 00 11",  // add w1, w0, #1
                        "e1 17 00 b9",           // str w1, [sp, #0x14]
                        "e2 13 00 b9",           // str w2, [sp, #0x10]
                        "e3 17 40 b9",           // ldr w3, [sp, #0x14]
                        "85 68 63 f8")           // ldr x5, [x4, x3]
                : Listing.decode(arch.disassembler,
                        "83 c1 01",              // add ecx, 1
                        "89 4c 24 14",           // mov [rsp + 0x14], ecx
                        "89 54 24 10",           // mov [rsp + 0x10], edx
                        "8b 6c 24 14",           // mov ebp, [rsp + 0x14]
                        "4c 8b 14 2f");          // mov r10, [rdi + rbp]
        MethodGraphs graphs = MethodGraphs.of(code, arch.registers);
        assertArrayEquals(new int[0], graphs.memoryDependencies(false).memoryDependencies(3));
        List<DependencyChain> chains = new LongDependencyChainRule(4, 8).apply(graphs, i -> 1);
        assertEquals(1, chains.size(), chains::toString);
        assertEquals(List.of(code.get(0), code.get(1), code.get(3), code.get(4)), chains.get(0).instructions());
        // Moving the stack pointer between them ends it, as a call does.
        List<Instruction> moved = arch == Architecture.AARCH64
                ? Listing.decode("01 04 00 11", "e1 17 00 b9", "ff 43 00 d1", "e3 17 40 b9", "85 68 63 f8")
                : Listing.decode(arch.disassembler, "83 c1 01", "89 4c 24 14", "48 83 ec 10", "8b 6c 24 14",
                        "4c 8b 14 2f");
        assertEquals(List.of(), new LongDependencyChainRule(4, 8).apply(moved, arch.registers, i -> 1));
    }

    // A spill whose reload is reached only through an arm the samples show wasn't taken: the
    // arm taken overwrites the slot, so the chain from the add doesn't go on to the reload.
    //
    //   +0x0   add w1, w0, #0x1
    //   +0x4   str w1, [sp, #0x14]
    //   +0x8   cbz w9, +0x14
    //   +0xc   str w2, [sp, #0x14]     the arm taken
    //   +0x10  b +0x18
    //   +0x14  nop                     the other arm
    //   +0x18  ldr w3, [sp, #0x14]
    //   +0x1c  ldr x5, [x4, x3]
    //   +0x20  ret
    @ParameterizedTest
    @EnumSource(Architecture.class)
    void chainsFollowASpillOnlyAlongThePathTaken(Architecture arch) {
        if (arch != Architecture.AARCH64) {
            return;
        }
        List<Instruction> code = Listing.decode("01 04 00 11", "e1 17 00 b9", "69 00 00 34", "e2 17 00 b9",
                "02 00 00 14", "1f 20 03 d5", "e3 17 40 b9", "85 68 63 f8", "c0 03 5f d6");
        LongDependencyChainRule rule = new LongDependencyChainRule(4, 8);
        List<DependencyChain> unsampled = rule.apply(code, arch.registers);
        assertEquals(1, unsampled.size(), unsampled::toString);
        assertEquals(List.of(code.get(0), code.get(1), code.get(6), code.get(7)), unsampled.get(0).instructions());
        assertEquals(List.of(), rule.apply(code, arch.registers, i -> i == code.get(3) ? 5 : 0));
    }

    @ParameterizedTest
    @EnumSource(Architecture.class)
    void followsNoSpillWithinOrAcrossIterations(Architecture arch) {
        boolean arm = arch == Architecture.AARCH64;
        String spill = arm ? "e1 17 00 b9" : "89 4c 24 14";
        String overwrite = arm ? "e2 17 00 b9" : "89 54 24 14";
        String load = arm ? "e3 17 40 b9" : "8b 6c 24 14";
        assertArrayEquals(new int[0], graph(arch, spill, overwrite, load).memoryDependencies(2));
        // cbz w4 / je skips the second store, so either could reach the load.
        String skip = arm ? "44 00 00 34" : "74 04";
        assertArrayEquals(new int[0], graph(arch, spill, skip, overwrite, load).memoryDependencies(3));
        // cbnz w3 / jne back to the load: nor is the slot carried round the loop.
        DependencyGraph loop = graph(arch, load, spill, arm ? "c3 ff ff 35" : "75 f6");
        assertArrayEquals(new int[0], loop.memoryDependencies(0));
        assertArrayEquals(new int[0], loop.loopCarriedMemoryDependencies(0));
        assertEquals(List.of(), loop.recurrences().stream()
                .filter(r -> r.carrier() != DependencyGraph.Carrier.REGISTER).toList());
    }

    @ParameterizedTest
    @EnumSource(Architecture.class)
    void separatesFramesFromFields(Architecture arch) {
        boolean arm = arch == Architecture.AARCH64;
        String spill = arm ? "e1 17 00 b9" : "89 4c 24 14";
        String load = arm ? "e3 17 40 b9" : "8b 6c 24 14";
        String moveStack = arm ? "ff 43 00 d1" : "48 83 ec 10"; // sub sp, 16
        String indexed = arm ? "e2 6b 26 b8" : "89 14 34"; // store at sp + x6 / rsp + rsi
        assertArrayEquals(new int[0], graph(arch, spill, moveStack, load).memoryDependencies(2));
        assertArrayEquals(new int[0], graph(arch, spill, indexed, load).memoryDependencies(2));
        // A field in a loop still matches across a stack adjustment.
        DependencyGraph field = arm ? graph(arch, "81 14 00 b9", moveStack, "83 14 40 b9", "a3 ff ff 35")
                : graph(arch, "89 4f 14", moveStack, "8b 57 14", "75 f4");
        assertArrayEquals(new int[] {0}, field.memoryDependencies(2));
        assertEquals(1, field.chainLength(2));
    }

    private static DependencyGraph graph(Architecture arch, String... bytes) {
        return MethodGraphs.of(Listing.decode(arch.disassembler, bytes), arch.registers).memoryDependencies(false);
    }
}
