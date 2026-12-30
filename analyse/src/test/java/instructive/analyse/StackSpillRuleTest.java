package instructive.analyse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import instructive.analyse.aarch64.Aarch64FrameModel;
import instructive.analyse.x86.X86FrameModel;
import instructive.disassemble.Instruction;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class StackSpillRuleTest {

    private static final StackSpillRule AARCH64 = new StackSpillRule(new Aarch64FrameModel());

    // A value spilled, another slot written, the value reloaded and used three times over:
    //
    //   +0x0   add w1, w0, #0x1
    //   +0x4   str w1, [sp, #0x14]     the spill
    //   +0x8   str w2, [sp, #0x10]     (or, for a call between them, blr x10)
    //   +0xc   ldr w3, [sp, #0x14]     the reload
    //   +0x10  add w4, w3, #0x1
    //   +0x14  add w5, w4, #0x1
    //   +0x18  add w6, w5, #0x1
    //   +0x1c  ret
    private static List<Instruction> spilled(String between) {
        return Listing.decode("01 04 00 11", "e1 17 00 b9", between, "e3 17 40 b9", "64 04 00 11", "85 04 00 11",
                "a6 04 00 11", "c0 03 5f d6");
    }

    private static final Map<Integer, Long> SAMPLES = Map.of(0x0, 2L, 0x10, 6L, 0x14, 2L);

    @Test
    void findsASpillWhoseReloadsDependentsHaveTheSamples() {
        List<Instruction> code = spilled("e2 13 00 b9");
        List<StackSpill> found = AARCH64.apply(code, Architecture.AARCH64.registers, samples(code, SAMPLES));
        assertEquals(1, found.size(), found::toString);
        StackSpill spill = found.get(0);
        assertEquals(List.of(0x4), offsets(spill.spills()));
        assertEquals(List.of("x1"), spill.registers());
        assertEquals(new FrameModel.StackSlot(0x14, 4), spill.slot());
        assertEquals(StackSpill.Reason.REGISTER_PRESSURE, spill.reason());
        assertEquals(Optional.empty(), spill.call());
        assertEquals(1, spill.reloads().size());
        StackSpill.Reload reload = spill.reloads().get(0);
        assertEquals(0xc, offset(reload.reload()));
        assertEquals(List.of(0x10, 0x14, 0x18), offsets(reload.dependents()));
        // The reload and its dependents: 8 of the method's 10 samples, not the add before it.
        assertEquals(8, spill.samples());
        assertEquals(List.of(0x4, 0xc, 0x10, 0x14, 0x18), offsets(spill.instructions()));
        // Fewer steps on, fewer samples.
        StackSpill near = new StackSpillRule(new Aarch64FrameModel(), 1, 0)
                .apply(code, Architecture.AARCH64.registers, samples(code, SAMPLES)).get(0);
        assertEquals(6, near.samples());
        assertEquals(List.of(0x10), offsets(near.reloads().get(0).dependents()));
    }

    @Test
    void aValueKeptAcrossACallIsSpilledForTheCall() {
        List<Instruction> code = spilled("40 01 3f d6");
        List<StackSpill> found = AARCH64.apply(code, Architecture.AARCH64.registers, samples(code, SAMPLES));
        assertEquals(1, found.size(), found::toString);
        StackSpill spill = found.get(0);
        assertEquals(StackSpill.Reason.CALL, spill.reason());
        assertEquals(0x8, offset(spill.call().orElseThrow()));
        assertEquals(StackSpill.Reason.CALL, spill.reloads().get(0).reason());
        assertTrue(spill.instructions().contains(spill.call().orElseThrow()));
    }

    // Too few of the method's samples near the reload, or none but on a load addressed from it,
    // whose samples are its own load's.
    @Test
    void needsSamplesOnTheReloadOrDependentsThatDontLoad() {
        List<Instruction> code = spilled("e2 13 00 b9");
        assertEquals(List.of(), AARCH64.apply(code, Architecture.AARCH64.registers,
                samples(code, Map.of(0x0, 100L, 0x10, 1L, 0x14, 1L))));
        // +0x10 ldr x5, [x4, x3]: addressed from the reload.
        List<Instruction> load = Listing.decode("01 04 00 11", "e1 17 00 b9", "e2 13 00 b9", "e3 17 40 b9",
                "85 68 63 f8", "c0 03 5f d6");
        assertEquals(List.of(), new StackSpillRule(new Aarch64FrameModel(), 4, 0).apply(load,
                Architecture.AARCH64.registers, samples(load, Map.of(0x0, 1L, 0x10, 9L))));
    }

    // The frame record (the caller's frame pointer and the return address) and a push and
    // pop of registers around a call into the VM aren't spills. Without samples, any spill
    // with a reload would be reported.
    @Test
    void theFrameRecordAndPushesArentSpills() {
        List<Instruction> code = Listing.decode("fd 7b 01 a9", // stp x29, x30, [sp, #0x10]
                "e1 0f bb a9",                                  // stp x1, x3, [sp, #-0x50]!
                "e1 0f c5 a8",                                  // ldp x1, x3, [sp], #0x50
                "fd 7b 41 a9",                                  // ldp x29, x30, [sp, #0x10]
                "c0 03 5f d6");
        assertEquals(List.of(), AARCH64.apply(code, Architecture.AARCH64.registers, instruction -> 0));
    }

    // Spills are paired along the paths taken: the arm taken stores the slot again, so the
    // reload's value is that store's, not the first spill's. Without samples either may
    // reach it: spills of one slot reaching one reload are one finding.
    //
    //   +0x0   add w1, w0, #0x1
    //   +0x4   str w1, [sp, #0x14]
    //   +0x8   cbz x9, +0x14
    //   +0xc   str w2, [sp, #0x14]     the arm taken
    //   +0x10  b +0x18
    //   +0x14  nop                     the other arm
    //   +0x18  ldr w3, [sp, #0x14]
    //   +0x1c  add w4, w3, #0x1
    //   +0x20  ret
    @Test
    void pairsSpillsAlongThePathsTaken() {
        List<Instruction> code = Listing.decode("01 04 00 11", "e1 17 00 b9", "69 00 00 b4", "e2 17 00 b9",
                "02 00 00 14", "1f 20 03 d5", "e3 17 40 b9", "64 04 00 11", "c0 03 5f d6");
        List<StackSpill> unsampled = AARCH64.apply(code, Architecture.AARCH64.registers, instruction -> 0);
        assertEquals(1, unsampled.size(), unsampled::toString);
        assertEquals(List.of(0x4, 0xc), offsets(unsampled.get(0).spills()));
        assertEquals(List.of("x1", "x2"), unsampled.get(0).registers());
        assertEquals(1, unsampled.get(0).reloads().size());
        List<StackSpill> sampled = AARCH64.apply(code, Architecture.AARCH64.registers,
                samples(code, Map.of(0xc, 5L, 0x1c, 5L)));
        assertEquals(1, sampled.size(), sampled::toString);
        assertEquals(List.of(0xc), offsets(sampled.get(0).spills()));
    }

    // C2 rotated the loop with an uninlined call in its condition (JDK 25, no SVE): its block of
    // reloads at +0x70 is entered only from the back-edge, falling into the header at +0x80,
    // so what reads them is in the next iteration. The output array, kept in [sp, #0x10]
    // across the call, is reloaded at +0x74 for +0xb0's address; the inputs' at +0x70 feed
    // +0x84 and +0x88, whose element loads (+0x94, +0xa0) have samples of their own, not
    // counted.
    @Test
    void followsReloadsRoundARotatedLoop() {
        Listing method = Architecture.AARCH64.load("sve/addWithCallInCondition-usesve0.tsv");
        List<StackSpill> found = AARCH64.apply(method.code(), Architecture.AARCH64.registers, method::count);
        assertEquals(2, found.size(), found::toString);
        StackSpill output = found.get(0);
        assertEquals(List.of(0xbc), offsets(output.spills()));
        assertEquals(StackSpill.Reason.CALL, output.reason());
        assertEquals(0xd0, offset(output.call().orElseThrow()));
        assertEquals(0x74, offset(output.reloads().get(0).reload()));
        assertTrue(offsets(output.reloads().get(0).dependents()).contains(0xb0), output::toString);
        assertEquals(215, output.samples());
        StackSpill inputs = found.get(1);
        assertEquals(List.of(0xb8), offsets(inputs.spills()));
        assertEquals(new FrameModel.StackSlot(0, 16), inputs.slot());
        List<Integer> dependents = offsets(inputs.reloads().get(0).dependents());
        assertTrue(dependents.containsAll(List.of(0x84, 0x88)), dependents::toString);
        assertTrue(!dependents.contains(0x94) && !dependents.contains(0xa0), dependents::toString);
        assertEquals(118, inputs.samples());
    }

    // 36 long accumulators (M2, JDK 25): most live in stack slots, spilled and reloaded with no
    // call in the loop. Each spill's share is small, the cost being spread over all of them
    // (RegisterSpillRule reports the loop); the one with most is reported: [sp, #0x90], stored
    // before the loop (+0x70) and in every iteration (+0x7a8), both reaching its reloads.
    @Test
    void findsRegisterPressure() {
        Listing method = Architecture.AARCH64.load("register-pressure.tsv");
        List<StackSpill> found = AARCH64.apply(method.code(), Architecture.AARCH64.registers, method::count);
        assertEquals(1, found.size(), found::toString);
        assertEquals(List.of(0x70, 0x7a8), offsets(found.get(0).spills()));
        assertEquals(StackSpill.Reason.REGISTER_PRESSURE, found.get(0).reason());
        assertEquals(0x7ec, offset(found.get(0).reloads().get(0).reload()));
        assertTrue(new StackSpillRule(new Aarch64FrameModel(), 4, 0)
                .apply(method.code(), Architecture.AARCH64.registers, method::count).size() > 30);
    }

    // Values kept across a call (C2's field update, JDK 25): the call's stores and reloads.
    @Test
    void findsValuesKeptAcrossACall() {
        Listing method = Architecture.AARCH64.load("field-across-call.tsv");
        StackSpill hottest = AARCH64.apply(method.code(), Architecture.AARCH64.registers, method::count).get(0);
        assertEquals(List.of(0x68), offsets(hottest.spills()));
        assertEquals(StackSpill.Reason.CALL, hottest.reason());
        assertEquals(0x98, offset(hottest.call().orElseThrow()));
        assertEquals(0xc0, offset(hottest.reloads().get(0).reload()));
        assertEquals(40, hottest.samples());
    }

    // x86 slow-divide: idiv needs eax and edx, so the sum is kept in [rsp] and added from
    // there, a reload folded into the add. It is stored before the loop (+0x7d), at the end of
    // each iteration (+0x17b) and after the loop (+0x219), each reaching one of its reloads:
    // one finding.
    @Test
    void findsAFoldedReloadOnX86() {
        Listing method = Architecture.X86.load("slow-divide.tsv");
        List<StackSpill> found = new StackSpillRule(new X86FrameModel())
                .apply(method.code(), Architecture.X86.registers, method::count);
        assertEquals(1, found.size(), found::toString);
        StackSpill spill = found.get(0);
        assertEquals(List.of(0x7d, 0x17b, 0x219), offsets(spill.spills()));
        assertEquals(List.of("rax", "r9"), spill.registers());
        assertEquals(StackSpill.Reason.REGISTER_PRESSURE, spill.reason());
        assertEquals(new FrameModel.StackSlot(0, 4), spill.slot());
        assertEquals("add eax, dword ptr [rsp]", spill.reloads().get(0).reload().text());
        assertEquals(12, spill.samples());
    }

    private static java.util.function.ToLongFunction<Instruction> samples(List<Instruction> code,
            Map<Integer, Long> byOffset) {
        return instruction -> byOffset.getOrDefault(offset(instruction), 0L);
    }

    private static int offset(Instruction instruction) {
        return (int) (instruction.address() - Listing.BASE);
    }

    private static List<Integer> offsets(List<Instruction> instructions) {
        return instructions.stream().map(StackSpillRuleTest::offset).toList();
    }
}
