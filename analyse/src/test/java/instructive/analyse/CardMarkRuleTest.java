package instructive.analyse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import instructive.analyse.CardMarkModel.CardCheck;
import instructive.analyse.CardMarkModel.CardIndex;
import instructive.analyse.CardMarkModel.CardStore;
import instructive.analyse.CardMarkModel.Compare;
import instructive.disassemble.Instruction;
import java.util.HexFormat;
import java.util.List;
import java.util.OptionalLong;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

class CardMarkRuleTest {
    private static final long BASE = Listing.BASE;

    static Stream<Arguments> reported() {
        // listing, the loop's header, each mark conditional (C) or not (U), the loop's
        // samples, the barriers' samples
        return Stream.of(
                // array[offset + (i & 7)] = values[i & 15] with Parallel GC, unrolled twice:
                // a card mark after each reference store
                arguments(Architecture.AARCH64, "card-mark.tsv", 0xb0, "UU", 199, 82),
                arguments(Architecture.X86, "card-mark.tsv", 0xb0, "UU", 198, 35),
                // four threads whose cards share a line of the card table: the same code
                arguments(Architecture.AARCH64, "card-mark-contended.tsv", 0xb0, "UU", 792, 59),
                arguments(Architecture.X86, "card-mark-contended.tsv", 0xb0, "UU", 796, 93),
                // -XX:+UseCondCardMark: each card loaded and compared with 0 first
                arguments(Architecture.AARCH64, "card-mark-conditional.tsv", 0xd4, "CC", 198, 78),
                arguments(Architecture.X86, "card-mark-conditional.tsv", 0xd7, "CC", 199, 69),
                // JDK 17
                arguments(Architecture.AARCH64, "card-mark-jdk17.tsv", 0xa0, "UU", 198, 59),
                arguments(Architecture.X86, "card-mark-jdk17.tsv", 0xa0, "UU", 199, 38));
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource
    void reported(Architecture architecture, String resource, int header, String kinds, long samples, long barrierSamples) {
        Listing method = architecture.load(resource);
        List<CardMarkInLoop> findings = new CardMarkRule(architecture.cardMarks).apply(method.code(), architecture.registers, method::count);
        assertEquals(1, findings.size(), () -> describe(findings));
        CardMarkInLoop found = findings.get(0);
        assertEquals(BASE + header, found.header(), () -> describe(findings));
        assertEquals(kinds, found.marks().stream().map(mark -> mark.conditional() ? "C" : "U").collect(Collectors.joining()),
                () -> describe(findings));
        assertEquals(samples, found.samples());
        assertEquals(barrierSamples, found.barrierSamples());
        assertEquals(method.total(), found.samples());
        for (CardMarkInLoop.CardMark mark : found.marks()) {
            // The barrier is a shift by 9 and a byte store; the store it follows, a 4-byte
            // compressed reference.
            assertTrue(mark.barrier().contains(mark.index()) && mark.barrier().contains(mark.dirty()));
            assertTrue(mark.index().text().matches("(lsr|shr) .*(#9|0x9)"), mark.index().text());
            assertTrue(mark.referenceStore().text().matches("str w.*|mov dword ptr .*"), mark.referenceStore().text());
            mark.check().ifPresent(check -> assertTrue(mark.barrier().contains(check)));
        }
        // Without samples, every loop with card marks: this one and C2's post-loop.
        List<CardMarkInLoop> unsampled = new CardMarkRule(architecture.cardMarks).apply(method.code(), architecture.registers);
        assertTrue(unsampled.stream().anyMatch(loop -> loop.header() == BASE + header), () -> describe(unsampled));
    }

    @Test
    void findsTheBarrierAfterEachStore() {
        Listing method = Architecture.AARCH64.load("card-mark.tsv");
        CardMarkInLoop found = new CardMarkRule(Architecture.AARCH64.cardMarks)
                .apply(method.code(), Architecture.AARCH64.registers, method::count).get(0);
        assertEquals(List.of(
                        List.of("str w13, [x5]", "lsr x13, x5, #9", "strb wzr, [x19, x13, lsl #0]"),
                        List.of("str w13, [x0]", "lsr x15, x0, #9", "strb wzr, [x19, x15, lsl #0]")),
                found.marks().stream().map(mark -> List.of(mark.referenceStore().text(), mark.index().text(), mark.dirty().text())).toList());
        Listing x86 = Architecture.X86.load("card-mark.tsv");
        CardMarkInLoop foundX86 = new CardMarkRule(Architecture.X86.cardMarks)
                .apply(x86.code(), Architecture.X86.registers, x86::count).get(0);
        assertEquals(List.of(
                        List.of("mov dword ptr [r8], r10d", "shr r8, 0x9", "mov byte ptr [r14 + r8], r12b"),
                        List.of("mov dword ptr [r11], r10d", "shr r10, 0x9", "mov byte ptr [r14 + r10], r12b")),
                foundX86.marks().stream().map(mark -> List.of(mark.referenceStore().text(), mark.index().text(), mark.dirty().text())).toList());
    }

    /**
     * In Docker on an Apple M2 (Linux AArch64), four threads sharing a line of the card
     * table took 11 ns a store against 1.6 ns with their cards 128 KiB apart, yet the card
     * stores' share of the samples fell: the stall was sampled at the top of the next
     * iteration. The barrier's samples understate a contended barrier's cost. (Other
     * machines, macOS on the same cores and GitHub Actions runners, didn't slow down with
     * two threads at all.)
     */
    @Test
    void aContendedBarriersCostLandsElsewhere() {
        CardMarkRule rule = new CardMarkRule(Architecture.AARCH64.cardMarks);
        Listing alone = Architecture.AARCH64.load("card-mark.tsv");
        Listing contended = Architecture.AARCH64.load("card-mark-contended.tsv");
        double aloneShare = rule.apply(alone.code(), Architecture.AARCH64.registers, alone::count).get(0).barrierShare();
        double contendedShare = rule.apply(contended.code(), Architecture.AARCH64.registers, contended::count).get(0).barrierShare();
        assertTrue(aloneShare > 0.3, "alone " + aloneShare);
        assertTrue(contendedShare < 0.1, "contended " + contendedShare);
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({
        // the same stores of ints: no barrier
        "AARCH64, store-ints.tsv",
        "X86, store-ints.tsv",
        // G1's post-barrier (JDK 25's default collector): the card is compared with the
        // young card value, 2, and dirtied on a slow path
        "AARCH64, box-integers.tsv",
        "X86, box-integers.tsv",
        "AARCH64, list-add.tsv",
        "X86, list-add.tsv",
        "AARCH64, new-pairs.tsv",
        "X86, new-pairs.tsv",
        // javac's Resolve.notOverriddenIn, two G1 post-barriers in a loop whose calls the
        // register model lets values through: a field load seemed to check the card with 0
        "AARCH64, g1-javac-not-overridden-in.tsv",
    })
    void notReported(Architecture architecture, String resource) {
        Listing method = architecture.load(resource);
        List<CardMarkInLoop> sampled = new CardMarkRule(architecture.cardMarks).apply(method.code(), architecture.registers, method::count);
        assertEquals(List.of(), sampled, () -> describe(sampled));
        List<CardMarkInLoop> unsampled = new CardMarkRule(architecture.cardMarks).apply(method.code(), architecture.registers);
        assertEquals(List.of(), unsampled, () -> describe(unsampled));
    }

    // javac compiling (perf/JavacLoop.java) on JDK 25, macOS aarch64, under the Serial and
    // Parallel collectors with and without UseCondCardMark: Infer$SubstBounds.
    // checkCompatibleUpperBounds, a large method with three loops that store references and
    // make calls, the register model letting registers other than a returning call's result
    // cross them. Byte fields of objects whose base seemed to come from a card index
    // (strb wzr, [x20, #0x10]) were taken for card stores and checks compared with 0, so
    // unconditional marks were reported as conditional (the model's cases below have the
    // instructions). Every mark is found, conditional exactly with the flag, in the hot loop.
    @ParameterizedTest(name = "{0}")
    @CsvSource({
        "card-mark-javac-check-compatible-upper-bounds-parallel.tsv, 11, false",
        "card-mark-javac-check-compatible-upper-bounds-parallel-conditional.tsv, 12, true",
        "card-mark-javac-check-compatible-upper-bounds-serial.tsv, 10, false",
        "card-mark-javac-check-compatible-upper-bounds-serial-conditional.tsv, 12, true",
    })
    void reportsJavacsCardMarks(String resource, int marks, boolean conditional) {
        Listing method = Architecture.AARCH64.load(resource);
        List<CardMarkInLoop> hot = new CardMarkRule(Architecture.AARCH64.cardMarks)
                .apply(method.code(), Architecture.AARCH64.registers, method::count);
        assertFalse(hot.isEmpty(), resource);
        List<CardMarkInLoop> all = new CardMarkRule(Architecture.AARCH64.cardMarks, 0)
                .apply(method.code(), Architecture.AARCH64.registers, method::count);
        List<CardMarkInLoop.CardMark> found = all.stream().flatMap(loop -> loop.marks().stream()).toList();
        assertEquals(marks, found.size(), () -> describe(all));
        for (CardMarkInLoop.CardMark mark : found) {
            assertEquals(conditional, mark.conditional(), () -> describe(all));
            // The card itself: the table's base plus the card index, no displacement.
            assertEquals(0, Architecture.AARCH64.registers.memoryAccesses(mark.dirty()).get(0).address().displacement(),
                    mark.dirty()::text);
            mark.check().ifPresent(check -> assertEquals(0,
                    Architecture.AARCH64.registers.memoryAccesses(check).get(0).address().displacement(), check::text));
        }
    }

    @Test
    void leavesColdLoopsAlone() {
        Listing method = Architecture.AARCH64.load("card-mark.tsv");
        CardMarkInLoop loop = new CardMarkRule(Architecture.AARCH64.cardMarks)
                .apply(method.code(), Architecture.AARCH64.registers, method::count).get(0);
        List<CardMarkInLoop> findings = new CardMarkRule(Architecture.AARCH64.cardMarks).apply(method.code(),
                Architecture.AARCH64.registers, instruction -> loop.instructions().contains(instruction) ? 0 : 10);
        assertTrue(findings.stream().noneMatch(found -> found.header() == loop.header()), () -> describe(findings));
        assertThrows(IllegalArgumentException.class, () -> new CardMarkRule(Architecture.X86.cardMarks, 2));
    }

    @Test
    void describesAarch64CardMarks() {
        CardMarkModel model = Architecture.AARCH64.cardMarks;
        assertEquals(new CardIndex("x5", 9), model.describe(aarch64("d349fcad", "lsr x13, x5, #9")).orElseThrow());
        assertEquals(new CardStore(List.of("x19", "x13")), model.describe(aarch64("382d6a7f", "strb wzr, [x19, x13]")).orElseThrow());
        assertEquals(new CardStore(List.of("x7")), model.describe(aarch64("390000ff", "strb wzr, [x7]")).orElseThrow());
        assertEquals(new CardCheck(List.of("x12"), OptionalLong.empty()),
                model.describe(aarch64("39c0018e", "ldrsb w14, [x12]")).orElseThrow());
        // G1 compares a loaded card with its young value.
        assertEquals(new Compare("x13", 2), model.describe(aarch64("710009bf", "cmp w13, #0x2")).orElseThrow());
        // Shifts by other amounts aren't card indexes; byte stores of other registers
        // aren't card marks.
        assertTrue(model.describe(aarch64("d344fcad", "lsr x13, x5, #4")).isEmpty());
        assertTrue(model.describe(aarch64("390000ec", "strb w12, [x7]")).isEmpty());
        // A card is addressed by the table's base and the card index alone: with a
        // displacement, a byte store of zero clears a boolean field, a byte load reads one.
        assertTrue(model.describe(aarch64("3900429f", "strb wzr, [x20, #0x10]")).isEmpty());
        assertTrue(model.describe(aarch64("3940300a", "ldrb w10, [x0, #0xc]")).isEmpty());
    }

    @Test
    void describesX86CardMarks() {
        CardMarkModel model = Architecture.X86.cardMarks;
        assertEquals(new CardIndex("r8", 9), model.describe(x86("49 c1 e8 09", "shr r8, 0x9")).orElseThrow());
        assertEquals(new CardStore(List.of("r14", "r8")),
                model.describe(x86("47 88 24 06", "mov byte ptr [r14 + r8], r12b")).orElseThrow());
        assertEquals(new CardStore(List.of("rdx")), model.describe(x86("c6 02 00", "mov byte ptr [rdx], 0x0")).orElseThrow());
        assertEquals(new CardCheck(List.of("rax"), OptionalLong.of(0)),
                model.describe(x86("80 38 00", "cmp byte ptr [rax], 0x0")).orElseThrow());
        assertEquals(new CardCheck(List.of("rdx"), OptionalLong.of(2)),
                model.describe(x86("80 3a 02", "cmp byte ptr [rdx], 0x2")).orElseThrow());
        assertTrue(model.describe(x86("49 c1 e8 04", "shr r8, 0x4")).isEmpty());
        assertTrue(model.describe(x86("41 88 18", "mov byte ptr [r8], bl")).isEmpty());
        assertTrue(model.describe(x86("41 c6 43 10 00", "mov byte ptr [r11 + 0x10], 0x0")).isEmpty());
        assertTrue(model.describe(x86("80 7a 0c 00", "cmp byte ptr [rdx + 0xc], 0x0")).isEmpty());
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

    private static String describe(List<CardMarkInLoop> findings) {
        return findings.stream()
                .map(found -> String.format("loop at +0x%x, %d samples, %d on barriers:%n%s", found.header() - BASE,
                        found.samples(), found.barrierSamples(), found.marks().stream()
                                .map(mark -> String.format("  %s after %s: %s", mark.conditional() ? "conditional" : "unconditional",
                                        mark.referenceStore().text(), mark.barrier().stream()
                                                .map(i -> String.format("+0x%x %s", i.address() - BASE, i.text()))
                                                .collect(Collectors.joining("; "))))
                                .collect(Collectors.joining("\n"))))
                .collect(Collectors.joining("\n"));
    }
}
