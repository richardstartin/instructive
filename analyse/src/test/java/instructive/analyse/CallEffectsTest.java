package instructive.analyse;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import instructive.disassemble.Instruction;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class CallEffectsTest {

    // A loop whose exit calls an uncommon trap, followed by a branch back to the loop's
    // header (code of another path, which C2 lays out after the trap):
    //
    //   +0x0   cmp w0, w1           loop
    //   +0x4   b.ge +0x10
    //   +0x8   add w0, w0, #0x1
    //   +0xc   b +0x0
    //   +0x10  mov w1, #-0x1c       uncommon trap
    //   +0x14  bl ...
    //   +0x18  b +0x0
    //
    // The trap never returns, so its path ends there and the branch after it isn't part
    // of the loop: nothing reaches it.
    @Test
    void anUncommonTrapEndsItsPath() {
        List<Instruction> code = Listing.decode(Architecture.AARCH64.disassembler, "1f 00 01 6b", "6a 00 00 54",
                "00 04 00 11", "fd ff ff 17", "61 03 80 12", "00 40 00 94", "fa ff ff 17");
        assertEquals("mov w1, #-0x1c", code.get(4).text());
        assertTrue(CallEffects.isUncommonTrap(code, 5));
        assertFalse(CallEffects.isUncommonTrap(code, 4));
        assertEndsItsPath(code, 5);

        // x86-64: cmp ecx, edx; jge; inc ecx; jmp; mov esi, 0xffffffe4; call; jmp.
        List<Instruction> x86 = Listing.decode(Architecture.X86.disassembler, "39 d1", "7d 04", "ff c1", "eb f8",
                "be e4 ff ff ff", "e8 00 01 00 00", "eb ec");
        assertEquals("mov esi, 0xffffffe4", x86.get(4).text());
        assertTrue(CallEffects.isUncommonTrap(x86, 5));
        assertEndsItsPath(x86, 5);
    }

    private static void assertEndsItsPath(List<Instruction> code, int trap) {
        ControlFlowGraph controlFlow = ControlFlowGraph.of(code);
        ControlFlowGraph.BasicBlock block = controlFlow.blocks().get(controlFlow.blockOf(trap));
        assertEquals(0, block.successors().length, block.toString());
        ControlFlowGraph.BasicBlock after = controlFlow.blocks().get(controlFlow.blockOf(trap + 1));
        assertEquals(0, after.predecessors().length, after.toString());
        assertEquals(1, controlFlow.loops().size(), controlFlow.loops().toString());
        assertFalse(controlFlow.loops().get(0).blocks().get(block.index()));
    }

    // A call that isn't to a trap, with a negative immediate moved to another register.
    @Test
    void aCallWithOtherArgumentsIsNoTrap() {
        // mov w2, #-0x1c; bl
        List<Instruction> code = Listing.decode(Architecture.AARCH64.disassembler, "62 03 80 12", "00 40 00 94");
        assertFalse(CallEffects.isUncommonTrap(code, 1));
    }

    // A Java call writes its result register: what follows depends on the call, not on the
    // value passed in that register (mov x0, x1; bl; post-call nop; add x2, x0, #0x1).
    @Test
    void aJavaCallWritesItsResult() {
        List<Instruction> code = Listing.decode(Architecture.AARCH64.disassembler, "e0 03 01 aa", "00 40 00 94",
                "1f 20 03 d5", "1f 00 80 f2", "02 04 00 91");
        assertEquals(Optional.of("x0"), CallEffects.result(code, 1));
        assertArrayEquals(new int[] {1}, DependencyGraph.of(code, Architecture.AARCH64.registers).dependencies(4));

        // mov rax, rbx; call; nop dword ptr [rax + rax + 0x100]; lea rdx, [rax + 0x1]
        List<Instruction> x86 = Listing.decode(Architecture.X86.disassembler, "48 89 d8", "e8 00 01 00 00",
                "0f 1f 84 00 00 01 00 00", "48 8d 50 01");
        assertEquals(Optional.of("rax"), CallEffects.result(x86, 1));
        assertArrayEquals(new int[] {1}, DependencyGraph.of(x86, Architecture.X86.registers).dependencies(3));
    }

    // An inline cache call (mov/movk x9 before the bl) returns a result too, as does a call
    // into the VM with an argument (mov x0, x28; mov x8, #...; movk x8, ...; blr x8).
    @Test
    void inlineCacheAndVmCallsWriteTheirResult() {
        List<Instruction> inlineCache = Listing.decode(Architecture.AARCH64.disassembler, "e9 ff 9f d2",
                "00 40 00 94");
        assertEquals(Optional.of("x0"), CallEffects.result(inlineCache, 1));
        List<Instruction> vm = Listing.decode(Architecture.AARCH64.disassembler, "e0 03 1c aa", "08 00 80 d2",
                "08 00 a0 f2", "00 01 3f d6");
        assertEquals("blr x8", vm.get(3).text());
        assertEquals(Optional.of("x0"), CallEffects.result(vm, 3));
    }

    // A stub call with no post-call nop (zero_blocks, a slow path saving registers around it)
    // keeps its registers, and an uncommon trap returns nothing.
    @Test
    void stubCallsAndTrapsKeepTheirRegisters() {
        List<Instruction> code = Listing.decode(Architecture.AARCH64.disassembler, "e0 03 01 aa", "00 40 00 94",
                "02 04 00 91");
        assertEquals(Optional.empty(), CallEffects.result(code, 1));
        assertArrayEquals(new int[] {0}, DependencyGraph.of(code, Architecture.AARCH64.registers).dependencies(2));
        List<Instruction> trap = Listing.decode(Architecture.AARCH64.disassembler, "61 03 80 12", "00 40 00 94",
                "1f 20 03 d5", "1f 00 80 f2");
        assertEquals(Optional.empty(), CallEffects.result(trap, 1));
    }
}
