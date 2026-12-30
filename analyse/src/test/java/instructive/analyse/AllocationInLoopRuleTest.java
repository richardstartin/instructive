package instructive.analyse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import instructive.disassemble.Instruction;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

class AllocationInLoopRuleTest {
    private static final long BASE = Listing.BASE;

    // A thread-local counter loaded, added to and stored back, with no compare against
    // another thread field: not a TLAB bump (G1's barrier queue indexes look like this).
    private static final String[] AARCH64_THREAD_COUNTER = {
        "80 1f 40 f9", // ldr x0, [x28, #0x38]
        "00 20 00 91", // add x0, x0, #0x8
        "80 1f 00 f9", // str x0, [x28, #0x38]
        "63 04 00 11", // add w3, w3, #0x1
        "7f 00 04 6b", // cmp w3, w4
        "6b ff ff 54", // b.lt (to the loop start)
        "c0 03 5f d6", // ret
    };

    // A 32-byte allocation: the TLAB's top bumped, compared with its end, stored back.
    private static final String[] AARCH64_ALLOCATION = {
        "80 e7 40 f9", // ldr x0, [x28, #0x1c8]
        "8b ef 40 f9", // ldr x11, [x28, #0x1d8]
        "0c 80 00 91", // add x12, x0, #0x20
        "9f 01 0b eb", // cmp x12, x11
        "02 01 00 54", // b.hs (to the slow path)
        "8c e7 00 f9", // str x12, [x28, #0x1c8]
        "09 00 00 f9", // str x9, [x0]
        "0a 08 00 b9", // str w10, [x0, #0x8]
        "63 04 00 11", // add w3, w3, #0x1
        "7f 00 04 6b", // cmp w3, w4
        "cb fe ff 54", // b.lt (to the loop start)
        "c0 03 5f d6", // ret
        "00 00 00 94", // bl (the slow path)
        "fb ff ff 17", // b (back to the add)
    };

    private static final String[] X86_THREAD_COUNTER = {
        "49 8b 47 38", // mov rax, qword ptr [r15 + 0x38]
        "48 83 c0 08", // add rax, 0x8
        "49 89 47 38", // mov qword ptr [r15 + 0x38], rax
        "ff c1", // inc ecx
        "39 d1", // cmp ecx, edx
        "7c ee", // jl (to the loop start)
        "c3", // ret
    };

    // The same allocation with lea computing the new top.
    private static final String[] X86_ALLOCATION = {
        "49 8b 87 c8 01 00 00", // mov rax, qword ptr [r15 + 0x1c8]
        "4c 8d 50 20", // lea r10, [rax + 0x20]
        "4d 3b 97 d8 01 00 00", // cmp r10, qword ptr [r15 + 0x1d8]
        "73 1c", // jae (to the slow path)
        "4d 89 97 c8 01 00 00", // mov qword ptr [r15 + 0x1c8], r10
        "48 c7 00 01 00 00 00", // mov qword ptr [rax], 0x1
        "c7 40 08 34 12 00 00", // mov dword ptr [rax + 0x8], 0x1234
        "ff c1", // inc ecx
        "39 d1", // cmp ecx, edx
        "7c d1", // jl (to the loop start)
        "c3", // ret
        "90", // nop (the slow path)
        "eb f6", // jmp (back to the inc)
    };

    static Stream<Arguments> reported() {
        // listing, the loop's header, the allocations' sizes in the order of their bumps
        // ("?" for a computed size), the loop's samples, the allocations' samples
        return Stream.of(
                // out[i] = d[i] into an Integer[]: Integer.valueOf allocates a 16-byte box.
                // On x86 C2 rotates the loop: the store of the new top comes first.
                arguments(Architecture.AARCH64, "box-integers.tsv", 0x10c, "16", 95, 10),
                arguments(Architecture.X86, "box-integers.tsv", 0x106, "16", 97, 82),
                // The same on JDK 17, where the TLAB's fields are at other offsets.
                arguments(Architecture.AARCH64, "box-integers-jdk17.tsv", 0x128, "16", 95, 45),
                arguments(Architecture.X86, "box-integers-jdk17.tsv", 0xe5, "16", 97, 43),
                // A Long is 24 bytes.
                arguments(Architecture.AARCH64, "box-longs.tsv", 0x70, "24", 94, 9),
                arguments(Architecture.X86, "box-longs.tsv", 0x70, "24", 98, 1),
                // list.add(d[i]): the box, and on AArch64 the growth of the list's array,
                // whose size is computed, on paths with no samples. On x86 the loop starts
                // at the allocation (+0xf0) and is entered in the middle, at +0x1a0; an
                // uncommon trap's call falling through into it made it a cycle headed +0xa5
                // rather than a natural loop.
                arguments(Architecture.AARCH64, "list-add.tsv", 0x350, "?,16,?", 77, 19),
                arguments(Architecture.X86, "list-add.tsv", 0x1a0, "16", 94, 5),
                // Integer s = 0; s += d[i]: JDK 17 (and 21) box every partial sum, two per
                // iteration of the loop unrolled twice; JDK 25's escape analysis removes them.
                arguments(Architecture.AARCH64, "sum-boxed-jdk17.tsv", 0xb0, "16,16", 96, 24),
                arguments(Architecture.X86, "sum-boxed-jdk17.tsv", 0xac, "16,16", 94, 78),
                // map.get(key) on a HashMap<Integer, String>, the key random from 1,000 up: on
                // JDK 25 the box is compared by reference with the node's key and passed to a
                // call C2 doesn't inline, so it is allocated.
                arguments(Architecture.AARCH64, "hash-map-lookup.tsv", 0x158, "16", 78, 24),
                // out[i] = new int[] {d[i], i}: a 24-byte array.
                arguments(Architecture.AARCH64, "new-pairs.tsv", 0x70, "24", 93, 33),
                arguments(Architecture.X86, "new-pairs.tsv", 0x71, "24", 97, 4));
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource
    void reported(Architecture architecture, String resource, int header, String sizes, long samples, long allocationSamples) {
        Listing method = architecture.load(resource);
        List<AllocationInLoop> findings = rule(architecture).apply(method.code(), architecture.registers, method::count);
        assertEquals(1, findings.size(), () -> describe(findings));
        AllocationInLoop found = findings.get(0);
        assertEquals(BASE + header, found.header(), () -> describe(findings));
        assertEquals(sizes, found.allocations().stream()
                .map(allocation -> allocation.size().isPresent() ? Long.toString(allocation.size().getAsLong()) : "?")
                .collect(Collectors.joining(",")), () -> describe(findings));
        assertEquals(samples, found.samples());
        assertEquals(allocationSamples, found.allocationSamples());
        for (AllocationInLoop.Allocation allocation : found.allocations()) {
            // Each initialises its object: at least its header.
            assertFalse(allocation.initialisation().isEmpty(), () -> describe(findings));
            assertTrue(allocation.fastPath().contains(allocation.store()));
            assertTrue(allocation.fastPath().contains(allocation.bump()));
        }
        // The loop is where the method spends its time.
        assertTrue(found.samples() * 10 >= method.total() * 7);
        // Without samples, every loop that allocates: this one, and any pre- or post-loop
        // C2 puts around it.
        List<AllocationInLoop> unsampled = rule(architecture).apply(method.code(), architecture.registers);
        assertTrue(unsampled.stream().anyMatch(loop -> loop.header() == BASE + header), () -> describe(unsampled));
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({
        // out[i] = d[i] & 127: every box comes from Integer's cache
        "AARCH64, box-small-integers.tsv",
        "X86, box-small-integers.tsv",
        // Integer s = 0; s += d[i]: on JDK 25, escape analysis removes the boxes
        "AARCH64, sum-boxed.tsv",
        "X86, sum-boxed.tsv",
        // the same lookup on JDK 17: C2 inlines it all and removes the box
        "AARCH64, hash-map-lookup-jdk17.tsv",
        // out[i] = d[i] on ints
        "AARCH64, copy-ints.tsv",
        "X86, copy-ints.tsv",
    })
    void notReported(Architecture architecture, String resource) {
        Listing method = architecture.load(resource);
        List<AllocationInLoop> sampled = rule(architecture).apply(method.code(), architecture.registers, method::count);
        assertEquals(List.of(), sampled, () -> describe(sampled));
        List<AllocationInLoop> unsampled = rule(architecture).apply(method.code(), architecture.registers);
        assertEquals(List.of(), unsampled, () -> describe(unsampled));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({"AARCH64", "X86"})
    void findsAnAllocationAndItsInitialisation(Architecture architecture) {
        String[] bytes = architecture == Architecture.X86 ? X86_ALLOCATION : AARCH64_ALLOCATION;
        List<AllocationInLoop> findings = rule(architecture).apply(Listing.decode(architecture.disassembler, bytes), architecture.registers);
        assertEquals(1, findings.size(), () -> describe(findings));
        AllocationInLoop.Allocation allocation = findings.get(0).allocations().get(0);
        assertEquals(32, allocation.size().getAsLong());
        // The two stores into the new object: its header and its class.
        assertEquals(2, allocation.initialisation().size(), () -> describe(findings));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({"AARCH64", "X86"})
    void leavesAThreadLocalCounterAlone(Architecture architecture) {
        String[] bytes = architecture == Architecture.X86 ? X86_THREAD_COUNTER : AARCH64_THREAD_COUNTER;
        List<AllocationInLoop> findings = rule(architecture).apply(Listing.decode(architecture.disassembler, bytes), architecture.registers);
        assertEquals(List.of(), findings, () -> describe(findings));
    }

    @Test
    void leavesColdLoopsAlone() {
        Listing method = Architecture.AARCH64.load("new-pairs.tsv");
        AllocationInLoop loop = rule(Architecture.AARCH64).apply(method.code(), Architecture.AARCH64.registers, method::count).get(0);
        // Every sample put outside the loop.
        List<AllocationInLoop> findings = rule(Architecture.AARCH64).apply(method.code(), Architecture.AARCH64.registers,
                instruction -> loop.instructions().contains(instruction) ? 0 : 10);
        assertEquals(List.of(), findings, () -> describe(findings));
        assertEquals(1, new AllocationInLoopRule(Architecture.AARCH64.allocation, 0).apply(method.code(), Architecture.AARCH64.registers,
                instruction -> loop.instructions().contains(instruction) ? 0 : 10).size());
        assertThrows(IllegalArgumentException.class, () -> new AllocationInLoopRule(Architecture.X86.allocation, -0.1));
    }

    private static AllocationInLoopRule rule(Architecture architecture) {
        return new AllocationInLoopRule(architecture.allocation);
    }

    private static String describe(List<AllocationInLoop> findings) {
        return findings.stream()
                .map(found -> String.format("loop at +0x%x, %d samples, %d on allocations:%n%s", found.header() - BASE,
                        found.samples(), found.allocationSamples(), found.allocations().stream()
                                .map(allocation -> String.format("  %s bytes, %d samples: %s; initialisation %s",
                                        allocation.size(), allocation.samples(), text(allocation.fastPath()), text(allocation.initialisation())))
                                .collect(Collectors.joining("\n"))))
                .collect(Collectors.joining("\n"));
    }

    private static String text(List<Instruction> instructions) {
        return instructions.stream().map(i -> String.format("+0x%x %s", i.address() - BASE, i.text())).collect(Collectors.joining("; "));
    }
}
