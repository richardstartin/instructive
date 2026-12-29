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
        // and the chain into the next load starts at the reload.
        for (boolean indexed : List.of(false, true)) {
            DependencyGraph graph = graphs.memoryDependencies(indexed);
            assertArrayEquals(new int[0], graph.memoryDependencies(4));
            assertArrayEquals(graphs.dependencies().dependencies(4), graph.dependencies(4));
            assertEquals(List.of(4, 5), graph.longestChainEndingAt(5));
        }
        assertEquals(List.of(), new LongDependencyChainRule(4, 8).apply(graphs, i -> 1));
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
