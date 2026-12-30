package instructive.analyse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import instructive.disassemble.Instruction;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Values carried round a loop through memory: MemoryLocations matches the accesses,
 * DependencyGraph and LongDependencyChainRule find the recurrences, IssueSchedule waits for
 * the stores. The listings were recorded by a kernel program on an M2 (JDK 25) and under
 * Rosetta (x86-64, JDK 25); each one's second line has its ns per element.
 */
class MemoryRecurrenceTest {

    @ParameterizedTest
    @EnumSource(Architecture.class)
    void findsAFieldUpdatedAfterACall(Architecture arch) {
        // total += w after the call: loaded from this (in a spill slot, as the call needs),
        // added to, stored; the next iteration loads it again.
        Listing method = arch.load("field-after-call.tsv");
        List<DependencyChain> memory = memoryChains(arch, method);
        assertEquals(1, memory.size(), memory.toString());
        DependencyChain chain = memory.get(0);
        assertEquals(DependencyChain.Kind.LOOP_CARRIED, chain.kind());
        assertEquals(Optional.empty(), chain.carriedRegister());
        boolean aarch64 = arch == Architecture.AARCH64;
        assertEquals(new DependencyChain.CarriedMemory(aarch64 ? "[[sp] + 0x10]" : "[[rsp] + 0x10]", false),
                chain.carriedMemory().orElseThrow());
        // AArch64 loads, adds and stores; x86 adds to memory in one instruction.
        assertEquals(aarch64 ? List.of("ldr x10, [x11, #0x10]", "add x10, x10, w0, sxtw", "str x10, [x11, #0x10]")
                : List.of("add qword ptr [r11 + 0x10], r10"), texts(chain.criticalPath()));
        // The pointer's load from the slot is part of the chain, not the cycle.
        assertTrue(texts(chain.instructions()).contains(aarch64 ? "ldr x11, [sp]" : "mov r11, qword ptr [rsp]"));
    }

    @ParameterizedTest
    @EnumSource(Architecture.class)
    void findsHistogramsCarriedThroughMemoryWhenTheirIndexesRepeat(Architecture arch) {
        boolean aarch64 = arch == Architecture.AARCH64;
        // hist[data[i] & 0xff]++, unrolled 4x: the same code over random and repeated keys
        // (0.37 against 2.01 ns/element on the M2), so the finding is the same and says it
        // holds when the indexes repeat. Repeated, each update waits for the last one's store,
        // through all four copies.
        for (String listing : List.of("histogram-random.tsv", "histogram-repeated.tsv", "histogram-long.tsv")) {
            Listing method = arch.load(listing);
            List<DependencyChain> memory = memoryChains(arch, method);
            DependencyChain hottest = memory.get(0);
            boolean ints = !listing.equals("histogram-long.tsv");
            String address = (aarch64 ? "[x2 + " : "[rdx + ") + (ints ? "4" : "8") + "*? + 0x10]";
            assertEquals(new DependencyChain.CarriedMemory(address, true), hottest.carriedMemory().orElseThrow(), listing);
            // Each copy loads, adds and stores on AArch64; x86 updates memory in one.
            assertEquals(aarch64 ? 12 : 4, hottest.criticalPathLength(), listing);
            assertTrue(hottest.samples() * 10 >= hottest.spanSamples() * 7, listing + ": " + hottest);
            // The post-loop's one copy, without samples, is the other.
            assertEquals(2, memory.size(), listing + ": " + memory);
            assertEquals(aarch64 ? 3 : 1, memory.get(1).criticalPathLength(), listing);
        }
    }

    @ParameterizedTest
    @EnumSource(Architecture.class)
    void leavesOutSpillsTheRuntimesStructuresAndCopies(Architecture arch) {
        boolean aarch64 = arch == Architecture.AARCH64;
        Set<String> thread = Set.of(aarch64 ? "x28" : "r15");
        // total += weight(a[i]) reads total before the call: C2 keeps it in a register,
        // spilled across the call, and stores the field without loading it again. The
        // spill slot's cycle is RegisterSpillRule's.
        Listing acrossCall = arch.load("field-across-call.tsv");
        assertEquals(List.of(), memoryChains(arch, acrossCall));
        // Allocation bumps the TLAB top in the thread every iteration: AllocationInLoopRule's.
        Listing boxes = arch.load("box-integers.tsv");
        assertFalse(new LongDependencyChainRule().apply(boxes.code(), arch.registers, boxes::count).stream()
                .noneMatch(chain -> chain.carriedMemory().isPresent()));
        assertEquals(List.of(), memoryChains(arch, boxes));
        // a[i] = a[i] - a[i - 1]: an index the loop counts never repeats.
        Listing encode = Architecture.X86.load("delta-encode.tsv");
        assertEquals(List.of(), new LongDependencyChainRule(thread).apply(encode.code(), Architecture.X86.registers,
                encode::count));
        if (aarch64) {
            // appender.container = appender.container: loaded and stored unchanged.
            Listing self = arch.load("g1-self-assignment-inlined-jdk17.tsv");
            assertEquals(List.of(), memoryChains(arch, self));
        }
    }

    @ParameterizedTest
    @EnumSource(Architecture.class)
    void theRegisterGraphIsUnchanged(Architecture arch) {
        Listing method = arch.load("field-after-call.tsv");
        ControlFlowGraph controlFlow = ControlFlowGraph.of(method.code());
        MemoryLocations memory = MemoryLocations.of(controlFlow, arch.registers);
        DependencyGraph registers = DependencyGraph.of(controlFlow, arch.registers);
        DependencyGraph both = DependencyGraph.of(controlFlow, arch.registers, memory, false);
        for (int i = 0; i < controlFlow.instructions().size(); i++) {
            assertEquals(List.of(), asList(registers.memoryDependencies(i)));
            assertEquals(asList(registers.dependencies(i)), asList(both.dependencies(i)));
            assertEquals(asList(registers.loopCarriedDependencies(i)), asList(both.loopCarriedDependencies(i)));
            // Chains never pass through a spill slot, so they are the registers'.
            assertEquals(registers.longestChainEndingAt(i), both.longestChainEndingAt(i));
            if (both.memoryDependencies(i).length > 0) {
                assertTrue(Arrays.stream(memory.loads(i, false)).noneMatch(memory::isFrame));
            }
        }
        assertTrue(registers.recurrences().stream().allMatch(r -> r.carrier() == DependencyGraph.Carrier.REGISTER));
        // Only the field's, through the pointer in the slot: none through the spill slots.
        assertEquals(List.of(arch == Architecture.AARCH64 ? "[[sp] + 0x10]" : "[[rsp] + 0x10]"),
                both.recurrences().stream().filter(r -> r.carrier() == DependencyGraph.Carrier.MEMORY)
                        .map(DependencyGraph.Recurrence::register).distinct().toList());
    }

    @ParameterizedTest
    @EnumSource(Architecture.class)
    void reloadsWaitForTheirSpillsInTheChart(Architecture arch) {
        // Within an iteration, a value spilled before the call is reloaded after it.
        Listing method = arch.load("field-across-call.tsv");
        IssueSchedule schedule = schedule(arch, method);
        String store = arch == Architecture.AARCH64 ? "str w15, [sp]" : "mov qword ptr [rsp], r9";
        String load = arch == Architecture.AARCH64 ? "ldr w12, [sp]" : "mov r9, qword ptr [rsp]";
        int storeRow = row(schedule, method, store);
        int loadRow = row(schedule, method, load);
        assertTrue(schedule.rows().get(loadRow).dependsOn(storeRow));
        assertTrue(schedule.rows().get(loadRow).start() >= schedule.rows().get(storeRow).end());
    }

    @ParameterizedTest
    @EnumSource(Architecture.class)
    void inferredIpcFallsWhenIndexesRepeat(Architecture arch) {
        // Modelled with each core's costs: on the M2 the repeated histogram's 4 elements an
        // iteration take 36 cycles (measured about 28: 2.0 ns/element at 3.5 GHz), random keys
        // 5.5 (measured about 5.2).
        String cpu = arch == Architecture.AARCH64 ? "apple-m2" : "skylake";
        for (String listing : List.of("histogram-random.tsv", "histogram-repeated.tsv", "histogram-long.tsv")) {
            Listing method = arch.load(listing);
            InferredIpc ipc = schedule(arch, method, cpu).inferredIpc().orElseThrow();
            assertTrue(ipc.dependsOnIndexes(), listing);
            InferredIpc.Path path = ipc.hottest();
            assertTrue(path.repeatedCycles() >= 3 * path.cycles(), listing + ": " + path);
            assertTrue(ipc.minimumRepeatedIpc() < 1.0, listing + ": " + path);
        }
        // Without indexed accesses, nothing changes; the field's load still waits for the
        // last iteration's store, the load, add and store's latencies each iteration at least.
        Listing field = arch.load("field-after-call.tsv");
        IssueSchedule schedule = schedule(arch, field, cpu);
        InferredIpc ipc = schedule.inferredIpc().orElseThrow();
        assertFalse(ipc.dependsOnIndexes());
        int cycle = 0;
        for (IssueSchedule.Row row : schedule.rows()) {
            String text = field.code().get(row.instruction()).text();
            if (text.contains("[x11, #0x10]") || text.contains("add x10, x10, w0") || text.contains("[r11 + 0x10]")) {
                cycle += Math.max(1, row.latency());
            }
        }
        assertTrue(ipc.hottest().cycles() >= cycle, ipc.hottest() + " against " + cycle);
    }

    private static List<DependencyChain> memoryChains(Architecture arch, Listing method) {
        Set<String> thread = Set.of(arch == Architecture.AARCH64 ? "x28" : "r15");
        return new LongDependencyChainRule(thread).apply(method.code(), arch.registers, method::count).stream()
                .filter(chain -> chain.carriedMemory().isPresent()).toList();
    }

    private static IssueSchedule schedule(Architecture arch, Listing method) {
        return schedule(arch, method, arch == Architecture.AARCH64 ? "neoverse-n1" : "skylake");
    }

    private static IssueSchedule schedule(Architecture arch, Listing method, String cpu) {
        long[] samples = method.code().stream().mapToLong(method::count).toArray();
        return IssueSchedule.ofHottestRegion(ControlFlowGraph.of(method.code()), arch.registers, arch.branches,
                InstructionCosts.forCpu(cpu).orElseThrow(), samples);
    }

    private static int row(IssueSchedule schedule, Listing method, String text) {
        for (int r = 0; r < schedule.rows().size(); r++) {
            if (method.code().get(schedule.rows().get(r).instruction()).text().equals(text)) {
                return r;
            }
        }
        throw new AssertionError("no row " + text);
    }

    private static List<String> texts(List<Instruction> instructions) {
        return instructions.stream().map(Instruction::text).toList();
    }

    private static List<Integer> asList(int[] values) {
        return java.util.Arrays.stream(values).boxed().toList();
    }
}
