package instructive.analyse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import instructive.analyse.CardMarkModel.Fence;
import instructive.analyse.CardMarkModel.RegionShift;
import instructive.analyse.CardMarkModel.Xor;
import instructive.disassemble.Instruction;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

class G1PostBarrierRuleTest {
    private static final long BASE = Listing.BASE;

    static Stream<Arguments> reported() {
        // listing, the loop's header, its samples, the samples on the barriers past their
        // region filters
        return Stream.of(
                // array[i & 1023] = values[i & 15]: the array survived a full GC, the values
                // are young, so every store crosses regions into a card that isn't young
                arguments(Architecture.AARCH64, "g1-old-to-young.tsv", 0x70, 197, 50),
                arguments(Architecture.AARCH64, "g1-old-to-young-jdk21.tsv", 0xf8, 197, 63),
                arguments(Architecture.AARCH64, "g1-old-to-young-jdk17.tsv", 0xd8, 196, 42),
                arguments(Architecture.X86, "g1-old-to-young-jdk21.tsv", 0xe7, 197, 112),
                arguments(Architecture.X86, "g1-old-to-young-jdk17.tsv", 0xc4, 200, 104),
                // Boxes stored into a list's array and an Integer[] that survived earlier
                // collections: old to young too
                arguments(Architecture.AARCH64, "list-add.tsv", 0x350, 77, 18),
                arguments(Architecture.X86, "list-add.tsv", 0x1a0, 94, 75),
                arguments(Architecture.AARCH64, "box-integers.tsv", 0x10c, 95, 15),
                // appender.container = appender.container.add(i), add returning this: the
                // appender survived a full GC, the container is young (RoaringBitmap #294)
                arguments(Architecture.AARCH64, "g1-self-assignment.tsv", 0x58, 38, 16),
                arguments(Architecture.X86, "g1-self-assignment.tsv", 0x43, 75, 44),
                // The same with add inlined: the barrier uses the appender's address, which
                // the loop doesn't write
                arguments(Architecture.AARCH64, "g1-self-assignment-inlined-jdk17.tsv", 0x9c, 99, 13),
                arguments(Architecture.X86, "g1-self-assignment-inlined-jdk17.tsv", 0x86, 98, 14));
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource
    void reported(Architecture architecture, String resource, int header, long samples, long barrierSamples) {
        Listing method = architecture.load(resource);
        List<G1PostBarrierInLoop> findings = new G1PostBarrierRule(architecture.cardMarks)
                .apply(method.code(), architecture.registers, method::count);
        assertEquals(1, findings.size(), () -> describe(findings));
        G1PostBarrierInLoop found = findings.get(0);
        assertEquals(BASE + header, found.header(), () -> describe(findings));
        assertEquals(samples, found.samples());
        assertEquals(barrierSamples, found.barrierSamples());
        assertTrue(found.barrierShare() >= G1PostBarrierRule.DEFAULT_MINIMUM_BARRIER_SHARE);
        for (G1PostBarrierInLoop.Barrier barrier : found.barriers()) {
            // 128 MiB heaps: 1 MiB regions
            assertEquals(1 << 20, barrier.regionSize());
            assertTrue(barrier.instructions().contains(barrier.regionCheck()));
            assertTrue(barrier.instructions().contains(barrier.cardIndex()));
            // The slow path's fence, reached when the card isn't young
            assertTrue(barrier.instructions().stream().anyMatch(i -> i.text().matches("dmb ish|lock add .*")),
                    () -> describe(findings));
        }
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({
        // The array and the values allocated just before: within a young region
        "AARCH64, g1-young-to-young.tsv",
        "X86, g1-young-to-young.tsv",
        // Both survived the full GC: within an old region
        "AARCH64, g1-old-to-old.tsv",
        "X86, g1-old-to-old.tsv",
        // Old to young on JDK 25 under Rosetta: the samples landed before the barrier, on
        // the array's address and the marking check, so the barrier has only 4%
        "X86, g1-old-to-young.tsv",
        // Old to old on a GitHub Actions runner (JDK 17): in this short loop the region
        // filter and its neighbours had 12% of the samples, nothing past it did
        "AARCH64, g1-old-to-old-ci-jdk17.tsv",
    })
    void barrierFoundButCheap(Architecture architecture, String resource) {
        Listing method = architecture.load(resource);
        List<G1PostBarrierInLoop> all = new G1PostBarrierRule(architecture.cardMarks, 0, 0)
                .apply(method.code(), architecture.registers, method::count);
        assertEquals(1, all.size(), () -> describe(all));
        assertTrue(all.get(0).barrierShare() < G1PostBarrierRule.DEFAULT_MINIMUM_BARRIER_SHARE, () -> describe(all));
        List<G1PostBarrierInLoop> reported = new G1PostBarrierRule(architecture.cardMarks)
                .apply(method.code(), architecture.registers, method::count);
        assertEquals(List.of(), reported, () -> describe(reported));
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({
        // The Serial and Parallel collectors' card marks: no region check, no young card
        "AARCH64, card-mark.tsv",
        "X86, card-mark.tsv",
        "AARCH64, card-mark-conditional.tsv",
        "X86, card-mark-conditional.tsv",
        // No reference stores
        "AARCH64, store-ints.tsv",
        "X86, store-ints.tsv",
        // The self-assignment checked first (RoaringBitmap #294): with add out of line the
        // store is never taken and C2 makes it an uncommon trap; inlined, add returns this,
        // and C2 removes the store
        "AARCH64, g1-self-assignment-checked.tsv",
        "X86, g1-self-assignment-checked.tsv",
        "AARCH64, g1-self-assignment-checked-inlined.tsv",
        "X86, g1-self-assignment-checked-inlined.tsv",
    })
    void noBarrier(Architecture architecture, String resource) {
        Listing method = architecture.load(resource);
        List<G1PostBarrierInLoop> findings = new G1PostBarrierRule(architecture.cardMarks, 0, 0)
                .apply(method.code(), architecture.registers);
        assertEquals(List.of(), findings, () -> describe(findings));
    }

    @Test
    void findsEveryPartOfTheBarrier() {
        Listing method = Architecture.AARCH64.load("g1-old-to-young.tsv");
        G1PostBarrierInLoop.Barrier barrier = new G1PostBarrierRule(Architecture.AARCH64.cardMarks)
                .apply(method.code(), Architecture.AARCH64.registers, method::count).get(0).barriers().get(0);
        assertEquals("str w18, [x14]", barrier.referenceStore().text());
        assertEquals("eor x17, x14, x0", barrier.regionCheck().text());
        assertEquals("lsr x17, x17, #20", barrier.regionShift().text());
        assertEquals("lsr x17, x14, #9", barrier.cardIndex().text());
        assertEquals("ldrb w15, [x17]", barrier.youngCheck().text());
        assertEquals(List.of("eor x17, x14, x0", "lsr x17, x17, #20", "cbz x17, 0x10d4", "lsr x17, x14, #9",
                        "add x17, x17, x15", "ldrb w15, [x17]", "cmp w15, #0x2", "dmb ish", "ldrb w15, [x17]",
                        "cbz w15, 0x10d4", "strb wzr, [x17]", "str x17, [x8, x15]", "mov x0, x17"),
                barrier.instructions().stream().map(Instruction::text).toList());

        Listing x86 = Architecture.X86.load("g1-old-to-young.tsv");
        G1PostBarrierInLoop.Barrier barrierX86 = new G1PostBarrierRule(Architecture.X86.cardMarks, 0, 0)
                .apply(x86.code(), Architecture.X86.registers, x86::count).get(0).barriers().get(0);
        assertEquals("mov dword ptr [rbp], r9d", barrierX86.referenceStore().text());
        assertEquals("xor r14, r13", barrierX86.regionCheck().text());
        assertEquals("shr r14, 0x14", barrierX86.regionShift().text());
        assertEquals("cmp byte ptr [r14], 0x2", barrierX86.youngCheck().text());
        assertTrue(barrierX86.instructions().stream().anyMatch(i -> i.text().equals("lock add dword ptr [rsp - 0x40], 0x0")));
    }

    /**
     * Storing a field's value back into it ({@code appender.container =
     * appender.container.add(i)}) runs the barrier like any other store: G1 doesn't check
     * whether the value changed, only whether it crosses regions.
     */
    @Test
    void findsTheBarrierOfASelfAssignment() {
        Listing method = Architecture.AARCH64.load("g1-self-assignment-inlined-jdk17.tsv");
        G1PostBarrierInLoop.Barrier barrier = new G1PostBarrierRule(Architecture.AARCH64.cardMarks)
                .apply(method.code(), Architecture.AARCH64.registers, method::count).get(0).barriers().get(0);
        // The store into the appender's field, the region check of the appender's address
        // (x10, moved from x27) and the container, and the card of the appender
        assertEquals("str w24, [x27, #0xc]", barrier.referenceStore().text());
        assertEquals("eor x11, x11, x10", barrier.regionCheck().text());
        assertEquals("lsr x10, x10, #9", barrier.cardIndex().text());
        assertEquals("ldrsb w11, [x0]", barrier.youngCheck().text());
        assertTrue(barrier.instructions().stream().anyMatch(i -> i.text().equals("dmb ish")));
        Listing x86 = Architecture.X86.load("g1-self-assignment.tsv");
        G1PostBarrierInLoop.Barrier barrierX86 = new G1PostBarrierRule(Architecture.X86.cardMarks)
                .apply(x86.code(), Architecture.X86.registers, x86::count).get(0).barriers().get(0);
        assertEquals("mov dword ptr [r11], r10d", barrierX86.referenceStore().text());
        assertEquals("xor r8, rax", barrierX86.regionCheck().text());
        assertTrue(barrierX86.instructions().stream().anyMatch(i -> i.text().equals("lock add dword ptr [rsp - 0x40], 0x0")));
    }

    @Test
    void reportsLoopsOnlyWhenTheBarrierIsHot() {
        Listing method = Architecture.AARCH64.load("g1-old-to-young.tsv");
        G1PostBarrierInLoop found = new G1PostBarrierRule(Architecture.AARCH64.cardMarks)
                .apply(method.code(), Architecture.AARCH64.registers, method::count).get(0);
        // A higher bar than the barrier's 25%
        assertEquals(List.of(), new G1PostBarrierRule(Architecture.AARCH64.cardMarks, 0.1, 0.3)
                .apply(method.code(), Architecture.AARCH64.registers, method::count));
        // Every sample outside the loop: cold
        assertEquals(List.of(), new G1PostBarrierRule(Architecture.AARCH64.cardMarks).apply(method.code(),
                Architecture.AARCH64.registers, instruction -> found.instructions().contains(instruction) ? 0 : 10));
        // Without samples, every loop with a barrier
        assertTrue(new G1PostBarrierRule(Architecture.AARCH64.cardMarks).apply(method.code(), Architecture.AARCH64.registers)
                .stream().anyMatch(loop -> loop.header() == found.header()));
        assertThrows(IllegalArgumentException.class, () -> new G1PostBarrierRule(Architecture.X86.cardMarks, 0.1, 1.5));
    }

    @Test
    void describesTheBarriersOperations() {
        CardMarkModel aarch64 = Architecture.AARCH64.cardMarks;
        assertEquals(new Xor(List.of("x14", "x0")), aarch64.describe(aarch64("ca0001d1", "eor x17, x14, x0")).orElseThrow());
        assertEquals(new RegionShift("x17", 20), aarch64.describe(aarch64("d354fe31", "lsr x17, x17, #20")).orElseThrow());
        assertEquals(new Fence(), aarch64.describe(aarch64("d5033bbf", "dmb ish")).orElseThrow());
        CardMarkModel x86 = Architecture.X86.cardMarks;
        assertEquals(new Xor(List.of("r14", "r13")), x86.describe(x86("4d 31 ee", "xor r14, r13")).orElseThrow());
        assertEquals(new RegionShift("r14", 20), x86.describe(x86("49 c1 ee 14", "shr r14, 0x14")).orElseThrow());
        assertEquals(new Fence(), x86.describe(x86("f0 83 44 24 c0 00", "lock add dword ptr [rsp - 0x40], 0x0")).orElseThrow());
        // A zeroing idiom isn't a region check.
        assertTrue(x86.describe(x86("4d 31 f6", "xor r14, r14")).isEmpty());
    }

    private static Instruction aarch64(String word, String text) {
        Instruction instruction = new instructive.disassemble.aarch64.Aarch64Disassembler().decode(Integer.parseUnsignedInt(word, 16), 0);
        assertEquals(text, instruction.text());
        return instruction;
    }

    private static Instruction x86(String bytes, String text) {
        Instruction instruction = Architecture.X86.disassembler.decode(HexFormat.ofDelimiter(" ").parseHex(bytes), 0, 0);
        assertEquals(text, instruction.text());
        return instruction;
    }

    private static String describe(List<G1PostBarrierInLoop> findings) {
        return findings.stream()
                .map(found -> String.format("loop at +0x%x, %d samples, %d (%.0f%%) on barriers:%n%s", found.header() - BASE,
                        found.samples(), found.barrierSamples(), 100 * found.barrierShare(), found.barriers().stream()
                                .map(barrier -> "  after " + barrier.referenceStore().text() + ": " + barrier.instructions().stream()
                                        .map(i -> String.format("+0x%x %s", i.address() - BASE, i.text()))
                                        .collect(Collectors.joining("; ")))
                                .collect(Collectors.joining("\n"))))
                .collect(Collectors.joining("\n"));
    }
}
