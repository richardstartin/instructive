package instructive.analyse.report;

import instructive.analyse.EncodingCachingRegisterModel;

import instructive.analyse.AllocationInLoop;
import instructive.analyse.AllocationInLoopRule;
import instructive.analyse.AllocationModel;
import instructive.analyse.BranchModel;
import instructive.analyse.CardMarkInLoop;
import instructive.analyse.CardMarkModel;
import instructive.analyse.CardMarkRule;
import instructive.analyse.CheckModel;
import instructive.analyse.ControlFlowGraph;
import instructive.analyse.DependencyChain;
import instructive.analyse.FailedCheck;
import instructive.analyse.FrameModel;
import instructive.analyse.PrePostLoopRule;
import instructive.analyse.PrePostLoops;
import instructive.analyse.RegisterSpillRule;
import instructive.analyse.RegisterSpills;
import instructive.analyse.SpillModel;
import instructive.analyse.InstructionRoles;
import instructive.analyse.FailedCheckRule;
import instructive.analyse.FetchInLoop;
import instructive.analyse.FetchInLoopRule;
import instructive.analyse.G1PostBarrierInLoop;
import instructive.analyse.G1PostBarrierRule;
import instructive.analyse.InductionModel;
import instructive.analyse.InferredIpc;
import instructive.analyse.IssueSchedule;
import instructive.analyse.MethodGraphs;
import instructive.analyse.Scratch;
import instructive.analyse.InlineCacheModel;
import instructive.analyse.CallTargetModel;
import instructive.analyse.SplicedCode;
import instructive.analyse.LongDependencyChainRule;
import instructive.analyse.LowIpcRule;
import instructive.analyse.InterpretedCall;
import instructive.analyse.InterpretedCallRule;
import instructive.analyse.NotEntrant;
import instructive.analyse.NotEntrantRule;
import instructive.analyse.MegamorphicCall;
import instructive.analyse.MegamorphicCallRule;
import instructive.analyse.MemoryOrderingModel;
import instructive.analyse.Microarchitecture;
import instructive.analyse.MissedReductionVectorisation;
import instructive.analyse.MissedReductionVectorisationRule;
import instructive.analyse.MissedVectorisation;
import instructive.analyse.MissedVectorisationRule;
import instructive.analyse.NotUnrolledLoop;
import instructive.analyse.NotUnrolledLoopRule;
import instructive.analyse.PointerChase;
import instructive.analyse.PointerChasingRule;
import instructive.analyse.SlowInstructionRule;
import instructive.analyse.StackSpill;
import instructive.analyse.StackSpillRule;
import instructive.analyse.SlowInstructions;
import instructive.analyse.UnpredictableBranchRule;
import instructive.analyse.UnpredictableBranches;
import instructive.analyse.VectorisationModel;
import instructive.disassemble.Disassembler;
import instructive.disassemble.Instruction;
import instructive.disassemble.RegisterModel;
import instructive.recording.Environment;
import instructive.recording.MethodRecord;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.function.Function;
import java.util.function.ToLongFunction;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Applies every rule in {@code instructive.analyse} to one recorded method and describes
 * each finding in one line: what was found, where (as offsets from the method's first
 * instruction, as {@link ProfileListing} shows them) and how many samples it covers.
 *
 * <p>Not thread-safe: an instance reuses its working buffers from one method to the next.
 */
public final class Analysis {
    /** Each rule's name, as findings are labelled, and what its findings mean, in a sentence. */
    public static final Map<String, String> RULES = rules();

    /**
     * What a call into the interpreter's latency and throughput leave out, for listings and
     * charts that show them beside the call.
     */
    public static final String INTERPRETER_CALL_COST = "a call into the interpreter: its latency and throughput "
            + "are the call instruction's, which model neither the C2I adapter (and the call's stub) it goes through "
            + "nor the interpreted callee it runs, together tens of nanoseconds a call (23 ns on an M2 for a callee "
            + "adding 1), where the model counts a cycle or so";

    private final Disassembler disassembler;
    private final RegisterModel registers;
    // Working buffers the methods' graphs are solved in, reused from one to the next.
    private final Scratch scratch = new Scratch();
    // The method being analysed's counters by byte offset from its code's start (zero where
    // there are none), reused from method to method: what the rules' sample counts read.
    private int[] countsByOffset = new int[0];
    private final InductionModel induction;
    private final CheckModel checks;
    private final BranchModel branches;
    private final InlineCacheModel inlineCaches;
    private final CallTargetModel callTargets;
    private final VectorisationModel vectorisation;
    private final MemoryOrderingModel ordering;
    private final AllocationModel allocation;
    private final CardMarkModel cardMarks;
    private final FrameModel frames;
    private final SpillModel spillMoves;
    private final Microarchitecture microarchitecture;
    // The recording's MaxVectorSize, if it has one and uses SVE: C2's SVE vector length.
    private final OptionalInt sveVectorBytes;

    /**
     * The SVE vector length a method's code was compiled for.
     *
     * @param bytes  the length in bytes
     * @param reason where it came from: the recording's {@code MaxVectorSize}, the code,
     *               or SVE's minimum, assumed
     */
    public record SveVectorLength(int bytes, String reason) {
        /** In bits, as SVE lengths are usually given. */
        public int bits() {
            return bytes * 8;
        }
    }

    private Analysis(String arch, Microarchitecture microarchitecture) {
        this(arch, microarchitecture, OptionalInt.empty());
    }

    private Analysis(String arch, Microarchitecture microarchitecture, OptionalInt sveVectorBytes) {
        this.sveVectorBytes = sveVectorBytes;
        disassembler = require(Disassembler.forArchitecture(arch), arch);
        // Remembered per encoding across the methods analysed: most encodings recur.
        registers = EncodingCachingRegisterModel.of(require(RegisterModel.forArchitecture(arch), arch));
        induction = require(InductionModel.forArchitecture(arch), arch);
        checks = require(CheckModel.forArchitecture(arch), arch);
        branches = require(BranchModel.forArchitecture(arch), arch);
        inlineCaches = require(InlineCacheModel.forArchitecture(arch), arch);
        callTargets = require(CallTargetModel.forArchitecture(arch), arch);
        vectorisation = require(VectorisationModel.forArchitecture(arch), arch);
        ordering = require(MemoryOrderingModel.forArchitecture(arch), arch);
        allocation = require(AllocationModel.forArchitecture(arch), arch);
        cardMarks = require(CardMarkModel.forArchitecture(arch), arch);
        frames = require(FrameModel.forArchitecture(arch), arch);
        spillMoves = require(SpillModel.forArchitecture(arch), arch);
        this.microarchitecture = microarchitecture;
    }

    /**
     * The analysis of code from an {@code os.arch}, with the costs of a common core of the
     * architecture ({@link Microarchitecture#assumedFor}).
     *
     * @throws IllegalArgumentException if the architecture isn't supported
     */
    public static Analysis forArchitecture(String arch) {
        return new Analysis(arch, require(Microarchitecture.assumedFor(arch), arch));
    }

    /**
     * The analysis of code recorded in {@code environment}: its architecture, and the costs
     * of the CPU it names ({@link Microarchitecture#of}).
     *
     * @throws IllegalArgumentException if the architecture isn't supported
     */
    public static Analysis of(Environment environment) {
        String arch = environment.osArch();
        return new Analysis(arch, require(Microarchitecture.of(environment), arch), recordedSveVectorBytes(environment));
    }

    // MaxVectorSize where SVE is in use (UseSVE above 0): HotSpot sets it to the vector
    // length, or the vector length to it if it is given smaller.
    private static OptionalInt recordedSveVectorBytes(Environment environment) {
        String useSve = environment.flag("UseSVE");
        String maxVectorSize = environment.flag("MaxVectorSize");
        if (useSve == null || maxVectorSize == null || useSve.equals("0")) {
            return OptionalInt.empty();
        }
        try {
            int bytes = Integer.parseInt(maxVectorSize);
            return bytes >= 16 && bytes <= 256 && Integer.bitCount(bytes) == 1 ? OptionalInt.of(bytes)
                    : OptionalInt.empty();
        } catch (NumberFormatException e) {
            return OptionalInt.empty();
        }
    }

    /**
     * The SVE vector length {@code code} was compiled for, if it uses SVE: the recording's
     * {@code MaxVectorSize}, else what the code shows ({@link
     * instructive.analyse.aarch64.SveVectorLength}), else 128 bits, SVE's minimum.
     */
    public Optional<SveVectorLength> sveVectorLength(ControlFlowGraph controlFlow) {
        if (!instructive.analyse.aarch64.SveVectorLength.usesSve(controlFlow.instructions())) {
            return Optional.empty();
        }
        Optional<instructive.analyse.aarch64.SveVectorLength.Inference> inferred =
                instructive.analyse.aarch64.SveVectorLength.infer(controlFlow, registers);
        if (sveVectorBytes.isPresent()) {
            int bytes = sveVectorBytes.getAsInt();
            String disagreement = inferred.filter(inference -> inference.bytes() != bytes)
                    .map(inference -> String.format(Locale.ROOT, "; %s suggest %d bits",
                            inference.method().description(), inference.bytes() * 8)).orElse("");
            return Optional.of(new SveVectorLength(bytes, "MaxVectorSize=" + bytes + " recorded" + disagreement));
        }
        return Optional.of(inferred.map(inference -> new SveVectorLength(inference.bytes(),
                        "inferred from " + inference.method().description()
                                + (inference.others() > 0 ? String.format(Locale.ROOT, " (%d of %d votes)",
                                        inference.votes(), inference.votes() + inference.others()) : "")))
                .orElse(new SveVectorLength(IssueSchedule.DEFAULT_SVE_VECTOR_BYTES,
                        "assumed: SVE's minimum, with no MaxVectorSize recorded and nothing in the code to show it")));
    }

    /** The microarchitecture whose instruction costs the analysis uses. */
    public Microarchitecture microarchitecture() {
        return microarchitecture;
    }

    private static <T> T require(Optional<T> model, String arch) {
        return model.orElseThrow(() -> new IllegalArgumentException("unsupported architecture: " + arch));
    }

    /** The branch model for the architecture. */
    public BranchModel branches() {
        return branches;
    }

    /** The JVM-level roles of a method's instructions: checks, spills, loop control, polls. */
    public InstructionRoles roles(ControlFlowGraph controlFlow) {
        return InstructionRoles.find(controlFlow, registers, checks, induction, inlineCaches, frames, spillMoves);
    }

    /**
     * {@code code}, {@code method}'s decoded instructions, with the StubRoutines it calls
     * spliced in from the recording's stub blobs, where their code was captured
     * ({@link SplicedCode}).
     */
    public SplicedCode splice(List<Instruction> code, Hotspots hotspots) {
        Map<Long, Optional<SplicedCode.StubCode>> decoded = new HashMap<>();
        return SplicedCode.of(code, callTargets, address -> decoded.computeIfAbsent(address, start ->
                hotspots.stubStartingAt(start).flatMap(stub -> hotspots.stubBytes(stub).map(bytes ->
                        new SplicedCode.StubCode(stub.name(), stub.address(), stub.length(),
                                disassembler.decodeAll(bytes, stub.address()))))));
    }

    /** The register model for the architecture. */
    public RegisterModel registers() {
        return registers;
    }

    /** The disassembler for the architecture. */
    public Disassembler disassembler() {
        return disassembler;
    }

    /**
     * One rule's finding.
     *
     * @param rule      the rule's name, a key of {@link #RULES}
     * @param samples   the samples the finding covers, by which findings are ranked
     * @param summary   what was found and where, in one line
     * @param addresses the addresses of the instructions the finding implicates, ascending
     *                  and distinct: the chain, the check, the call and its setup, the
     *                  barrier... ({@code gantt} shades their rows); for LowIpc, every
     *                  instruction on the hot region's taken paths
     */
    public record Finding(String rule, long samples, String summary, List<Long> addresses) {
        public Finding {
            // Analysis's own lists are immutable already, and unboxed: copying would box them.
            addresses = addresses instanceof Addresses ? addresses : List.copyOf(addresses);
        }

        /** A finding implicating no instruction in particular. */
        public Finding(String rule, long samples, String summary) {
            this(rule, samples, summary, List.of());
        }
    }

    /**
     * What the analysis found in one method.
     *
     * @param findings    every rule's findings, the ones covering most samples first
     * @param ipc         the inferred IPC of its hot region, as {@code gantt} draws it by
     *                    default; empty without code, or when it is withheld
     * @param ipcWithheld why the region's IPC isn't inferred ({@link #ipcWithheld}), if it isn't
     */
    public record MethodAnalysis(List<Finding> findings, Optional<InferredIpc> ipc, Optional<String> ipcWithheld) {
        public MethodAnalysis {
            findings = List.copyOf(findings);
        }
    }

    /**
     * Why no IPC is inferred for {@code schedule}'s region of {@code method}, if it isn't:
     * a taken path through it makes the call the agent marked as going into the
     * interpreter. The model costs that call as one instruction, but each one runs the
     * call's stub, a C2I adapter and the callee in the interpreter: tens of nanoseconds
     * (23 ns on an M2 for a callee adding 1, against 2.4 compiled), far more than the
     * region's own instructions, so an IPC inferred from them would say the region is fast
     * when it is dominated by the call. A call only on paths not taken leaves it alone.
     *
     * @param code the method's instructions, which the schedule's rows index
     */
    public static Optional<String> ipcWithheld(IssueSchedule schedule, List<Instruction> code, MethodRecord method) {
        if (!method.hasInterpreterCall()) {
            return Optional.empty();
        }
        long call = method.codeBegin() + method.interpreterCall();
        Optional<InferredIpc> ipc = schedule.inferredIpc();
        boolean taken = ipc.isPresent() && ipc.get().taken().stream()
                .flatMapToInt(path -> java.util.Arrays.stream(path.rows()))
                .anyMatch(row -> code.get(schedule.rows().get(row).instruction()).address() == call);
        if (!taken) {
            return Optional.empty();
        }
        return Optional.of(String.format(Locale.ROOT, "no inferred IPC: the call at +0x%x goes into the interpreter "
                + "(InterpretedCall), which the model costs as one instruction, though each call runs its stub, a C2I "
                + "adapter and the interpreted callee, tens of nanoseconds, more than the rest of the code here",
                method.interpreterCall()));
    }

    /**
     * Every rule's findings in {@code method}, the ones covering most samples first; empty
     * if its code wasn't captured.
     */
    public List<Finding> apply(MethodRecord method) {
        return analyse(method).findings();
    }

    /** Every rule's findings in {@code method}, and its inferred IPC. */
    public MethodAnalysis analyse(MethodRecord method) {
        if (method.code() == null) {
            return new MethodAnalysis(List.of(), Optional.empty(), Optional.empty());
        }
        long base = method.codeBegin();
        List<Instruction> code = disassembler.decodeAll(method.code(), base);
        try {
            return analyse(method, base, code, expandCounts(method));
        } finally {
            clearCounts(method);
        }
    }

    // The method's counters at their offsets in countsByOffset, which is long enough for its
    // code and zero elsewhere: a rule's sample count is then an array read, not a search of
    // the counters (rules asked about 15 times an instruction).
    private int[] expandCounts(MethodRecord method) {
        int length = method.code().length;
        if (countsByOffset.length < length) {
            countsByOffset = new int[Math.max(length, countsByOffset.length * 2)];
        }
        int[] offsets = method.pcOffsets();
        int[] counts = method.counts();
        for (int k = 0; k < offsets.length; k++) {
            if (offsets[k] >= 0 && offsets[k] < length) {
                countsByOffset[offsets[k]] = counts[k];
            }
        }
        return countsByOffset;
    }

    // Zeroes what expandCounts set, for the next method.
    private void clearCounts(MethodRecord method) {
        for (int offset : method.pcOffsets()) {
            if (offset >= 0 && offset < countsByOffset.length) {
                countsByOffset[offset] = 0;
            }
        }
    }

    private MethodAnalysis analyse(MethodRecord method, long base, List<Instruction> code, int[] countAt) {
        // The samples at each instruction's address, as MethodRecord.countAt gives them.
        ToLongFunction<Instruction> samples = instruction -> countAt[(int) (instruction.address() - base)];
        Describer describe = new Describer(base);
        List<Finding> findings = new ArrayList<>();
        // Every byte's samples, as charts count them: LowIpcRule.infer's region's.
        long[] bytes = new long[code.size()];
        for (int i = 0; i < bytes.length; i++) {
            Instruction instruction = code.get(i);
            int offset = (int) (instruction.address() - base);
            long total = 0;
            for (int b = 0; b < instruction.length(); b++) {
                total += countAt[offset + b];
            }
            bytes[i] = total;
        }
        // Every rule analyses the same graphs, built once (each rule building its own was most
        // of the analysis's time).
        MethodGraphs graphs = MethodGraphs.of(code, registers, scratch);
        IssueSchedule hot = code.isEmpty() ? null : IssueSchedule.ofHottestRegion(graphs,
                branches, microarchitecture.costs(), bytes);
        // Not inferred, and so no LowIpc finding, when the hot region calls into the interpreter.
        Optional<String> ipcWithheld = hot == null ? Optional.empty() : ipcWithheld(hot, code, method);
        Optional<InferredIpc> ipc = hot == null || ipcWithheld.isPresent() ? Optional.empty() : hot.inferredIpc();
        add(findings, "LowIpc", ipc.filter(found -> found.maximumIpc() < LowIpcRule.DEFAULT_MAXIMUM_IPC).stream().toList(),
                InferredIpc::samples, describe::lowIpc, found -> found.taken().stream()
                        .flatMapToInt(path -> java.util.Arrays.stream(path.rows()))
                        .mapToObj(row -> code.get(hot.rows().get(row).instruction())).toList());
        add(findings, "LongDependencyChain", new LongDependencyChainRule(Set.of(frames.threadRegister())).apply(graphs, samples),
                DependencyChain::samples, describe::chain, DependencyChain::instructions);
        // A vectorised loop's pre- and post-loops handle one element an iteration by design:
        // where they're hot (short arrays) the PrePostLoop finding says so, and they aren't
        // reported as loops C2 didn't unroll.
        List<PrePostLoops> prePost = new PrePostLoopRule(vectorisation).apply(graphs, samples);
        Set<Long> edgeLoops = prePost.stream()
                .flatMap(found -> Stream.concat(found.preLoops().stream(), found.postLoops().stream()))
                .map(PrePostLoops.Edge::header).collect(Collectors.toSet());
        add(findings, "NotUnrolledLoop", new NotUnrolledLoopRule(induction).apply(graphs, samples).stream()
                        .filter(found -> !edgeLoops.contains(found.header())).toList(),
                NotUnrolledLoop::samples, describe::notUnrolled,
                found -> concat(found.stepInstructions(), found.calls()));
        add(findings, "PointerChasing", new PointerChasingRule().apply(graphs, samples),
                PointerChase::chaseSamples, describe::pointerChase,
                found -> concat(found.cycle(), found.loads(), found.dereferences()));
        add(findings, "FailedCheck", new FailedCheckRule(checks).apply(graphs, samples),
                FailedCheck::samples, describe::failedCheck, FailedCheck::checks);
        add(findings, "UnpredictableBranch", new UnpredictableBranchRule(branches).apply(graphs, samples),
                UnpredictableBranches::samples, describe::unpredictable, found -> found.branches().stream()
                        .flatMap(branch -> Stream.of(branch.load(), branch.condition(), branch.branch())).toList());
        // A call the agent marked as entering the interpreter has the adapter's samples on
        // it, not a dispatch stub's: it isn't reported as megamorphic too.
        long interpreterCall = method.hasInterpreterCall() ? base + method.interpreterCall() : -1;
        add(findings, "InterpretedCall", new InterpretedCallRule().apply(graphs, interpreterCall, samples),
                InterpretedCall::samples, describe::interpreted, found -> concat(List.of(found.call()), found.stub()));
        add(findings, "MegamorphicCall", new MegamorphicCallRule(inlineCaches).apply(graphs, samples).stream()
                        .filter(found -> found.call().address() != interpreterCall).toList(),
                MegamorphicCall::samples, describe::megamorphic, found -> concat(found.setup(), List.of(found.call())));
        add(findings, "MissedVectorisation", new MissedVectorisationRule(vectorisation).apply(graphs, samples),
                MissedVectorisation::samples, describe::missedVectorisation,
                found -> found.copies().stream().flatMap(List::stream).toList());
        add(findings, "MissedReductionVectorisation",
                new MissedReductionVectorisationRule(vectorisation).apply(graphs, samples),
                MissedReductionVectorisation::samples, describe::missedReduction,
                found -> concat(found.reductions(), found.elements().stream().flatMap(List::stream).toList()));
        add(findings, "FetchInLoop", new FetchInLoopRule(ordering).apply(graphs, samples),
                FetchInLoop::samples, describe::fetchInLoop,
                found -> found.accesses().stream().map(FetchInLoop.Access::instruction).toList());
        add(findings, "AllocationInLoop", new AllocationInLoopRule(allocation).apply(graphs, samples),
                AllocationInLoop::samples, describe::allocation, found -> found.allocations().stream()
                        .flatMap(allocation -> Stream.of(List.of(allocation.bump(), allocation.store()),
                                allocation.fastPath(), allocation.initialisation()).flatMap(List::stream)).toList());
        add(findings, "CardMark", new CardMarkRule(cardMarks).apply(graphs, samples),
                CardMarkInLoop::samples, describe::cardMark, found -> found.marks().stream()
                        .flatMap(mark -> Stream.of(List.of(mark.index(), mark.dirty()), mark.check().stream().toList(),
                                mark.barrier()).flatMap(List::stream)).toList());
        add(findings, "G1PostBarrier", new G1PostBarrierRule(cardMarks).apply(graphs, samples),
                G1PostBarrierInLoop::samples, describe::g1Barrier, found -> found.barriers().stream()
                        .flatMap(barrier -> barrier.instructions().stream()).toList());
        add(findings, "PrePostLoop", prePost,
                PrePostLoops::edgeSamples, describe::prePost, PrePostLoops::instructions);
        add(findings, "RegisterSpill", new RegisterSpillRule(frames, spillMoves).apply(graphs, samples),
                RegisterSpills::spillSamples, describe::spills, RegisterSpills::instructions);
        add(findings, "StackSpill", new StackSpillRule(frames).apply(graphs, samples),
                StackSpill::samples, found -> describe.stackSpill(found, method.count()), StackSpill::instructions);
        add(findings, "SlowInstruction", new SlowInstructionRule(microarchitecture.costs()).apply(graphs,
                samples), SlowInstructions::slowSamples, describe::slow,
                found -> found.instructions().stream().map(SlowInstructions.Slow::instruction).toList());
        // Context for everything else: all the method's samples were taken in code that is no
        // longer entered.
        add(findings, "NotEntrant", new NotEntrantRule().apply(graphs.controlFlow()), found -> method.count(),
                found -> describe.notEntrant(found, method), found -> List.of(found.entry()));
        findings.sort(Comparator.comparingLong(Finding::samples).reversed());
        return new MethodAnalysis(findings, ipc, ipcWithheld);
    }

    /**
     * The samples on each instruction counting every byte of it, as {@code gantt} counts
     * them (counters are per byte on x86, though samples land on instruction starts).
     */
    /**
     * The samples on each of {@code code}, {@code method}'s instructions decoded at its
     * {@code codeBegin}, counting every byte of an instruction (as charts do).
     */
    public static long[] samples(MethodRecord method, List<Instruction> code) {
        // One walk of the counters alongside the instructions, in address order.
        int[] offsets = method.pcOffsets();
        int[] counts = method.counts();
        long base = method.codeBegin();
        long[] samples = new long[code.size()];
        int k = 0;
        int previous = Integer.MIN_VALUE;
        for (int i = 0; i < samples.length; i++) {
            Instruction instruction = code.get(i);
            int start = (int) (instruction.address() - base);
            if (start < previous) {
                // Not in address order: find the first counter at or after its start again.
                k = 0;
            }
            previous = start;
            int end = start + instruction.length();
            while (k < offsets.length && offsets[k] < start) {
                k++;
            }
            long total = 0;
            for (int j = k; j < offsets.length && offsets[j] < end; j++) {
                total += counts[j];
            }
            samples[i] = total;
        }
        return samples;
    }

    static ToLongFunction<Instruction> everyByte(MethodRecord method, long base) {
        return instruction -> {
            long total = 0;
            for (int b = 0; b < instruction.length(); b++) {
                total += method.countAt((int) (instruction.address() - base) + b);
            }
            return total;
        };
    }

    /**
     * The inferred IPC in a line: "inferred IPC 1.50: 36 instructions in 24 cycles per
     * iteration of loop +0xc0, iterations overlapped", or with several taken paths "inferred
     * IPC 2.21-2.57 over 4 taken paths of 16: 28-36 instructions in 12-14 cycles per ...".
     */
    public static String describe(InferredIpc ipc, long base) {
        return describe(ipc, address -> String.format(Locale.ROOT, "+0x%x", address - base));
    }

    /** {@link #describe(InferredIpc, long)} with addresses located by {@code location}. */
    public static String describe(InferredIpc ipc, java.util.function.LongFunction<String> location) {
        return "inferred IPC " + amounts(ipc) + " " + region(ipc, location) + repeated(ipc);
    }

    // "1.50: 36 instructions in 24 cycles", or ranges over the taken paths.
    private static String amounts(InferredIpc ipc) {
        if (ipc.taken().size() == 1) {
            InferredIpc.Path path = ipc.taken().get(0);
            String which = ipc.takenPaths() > 1
                    ? String.format(Locale.ROOT, " on the hottest of %d taken paths (more than %d) of %d",
                            ipc.takenPaths(), IssueSchedule.MAXIMUM_PATHS, ipc.paths())
                    : ipc.paths() > 1 ? " on the 1 taken path of " + ipc.paths() : "";
            return String.format(Locale.ROOT, "%.2f%s: %d instructions in %s cycles", path.ipc(), which,
                    path.instructions(), cycles(path.cycles()));
        }
        String ipcs = range(String.format(Locale.ROOT, "%.2f", ipc.minimumIpc()),
                String.format(Locale.ROOT, "%.2f", ipc.maximumIpc()));
        String instructions = range(Integer.toString(ipc.taken().stream().mapToInt(InferredIpc.Path::instructions)
                .min().orElseThrow()), Integer.toString(ipc.taken().stream().mapToInt(InferredIpc.Path::instructions)
                .max().orElseThrow()));
        String cycles = range(cycles(ipc.taken().stream().mapToDouble(InferredIpc.Path::cycles).min().orElseThrow()),
                cycles(ipc.taken().stream().mapToDouble(InferredIpc.Path::cycles).max().orElseThrow()));
        return String.format(Locale.ROOT, "%s over %d taken paths of %d: %s instructions in %s cycles", ipcs,
                ipc.taken().size(), ipc.paths(), instructions, cycles);
    }

    // What the IPC falls to when indexed accesses all repeat their indexes, if it does.
    private static String repeated(InferredIpc ipc) {
        if (!ipc.dependsOnIndexes()) {
            return "";
        }
        String ipcs = ipc.taken().size() == 1 ? String.format(Locale.ROOT, "%.2f", ipc.taken().get(0).repeatedIpc())
                : range(String.format(Locale.ROOT, "%.2f", ipc.minimumRepeatedIpc()),
                        String.format(Locale.ROOT, "%.2f", ipc.maximumRepeatedIpc()));
        String cycles = range(cycles(ipc.taken().stream().mapToDouble(InferredIpc.Path::repeatedCycles).min()
                .orElseThrow()), cycles(ipc.taken().stream().mapToDouble(InferredIpc.Path::repeatedCycles).max()
                .orElseThrow()));
        return String.format(Locale.ROOT, "; %s (%s cycles) if its indexed updates repeat their indexes, each "
                + "waiting for the last one's store (hist[x]++ with one key)", ipcs, cycles);
    }

    private static String range(String low, String high) {
        return low.equals(high) ? low : low + "-" + high;
    }

    private static String region(InferredIpc ipc, java.util.function.LongFunction<String> location) {
        if (!ipc.inLoop()) {
            return "through the method from its entry";
        }
        return ipc.overlapped()
                ? String.format(Locale.ROOT, "per iteration of loop %s, iterations overlapped", location.apply(ipc.header()))
                : String.format(Locale.ROOT, "through loop %s once (no taken path goes round it)",
                        location.apply(ipc.header()));
    }

    // Whole cycles without decimals.
    private static String cycles(double cycles) {
        return Math.abs(cycles - Math.rint(cycles)) < 0.005 ? Long.toString(Math.round(cycles))
                : String.format(Locale.ROOT, "%.2f", cycles);
    }


    private static <T> void add(List<Finding> findings, String rule, List<T> found, ToLongFunction<T> samples,
            Function<T, String> summary, Function<T, List<Instruction>> implicated) {
        for (T finding : found) {
            findings.add(new Finding(rule, samples.applyAsLong(finding), summary.apply(finding),
                    addresses(implicated.apply(finding))));
        }
    }

    // The distinct addresses of the instructions (nulls left out), ascending: sorted as
    // primitives and kept unboxed, since every finding has a list (most are minor ones,
    // never printed).
    private static List<Long> addresses(List<Instruction> instructions) {
        long[] addresses = new long[instructions.size()];
        int count = 0;
        for (Instruction instruction : instructions) {
            if (instruction != null) {
                addresses[count++] = instruction.address();
            }
        }
        Arrays.sort(addresses, 0, count);
        int distinct = 0;
        for (int i = 0; i < count; i++) {
            if (distinct == 0 || addresses[i] != addresses[distinct - 1]) {
                addresses[distinct++] = addresses[i];
            }
        }
        if (distinct == 0) {
            return List.of();
        }
        return new Addresses(distinct == addresses.length ? addresses : Arrays.copyOf(addresses, distinct));
    }

    // A finding's addresses, boxed only when read: every finding has a list and most are
    // minor ones, never printed. Immutable, ascending, distinct; equal to any list of the
    // same addresses.
    private static final class Addresses extends java.util.AbstractList<Long> implements java.util.RandomAccess {
        private final long[] addresses;

        Addresses(long[] addresses) {
            this.addresses = addresses;
        }

        @Override
        public Long get(int index) {
            return addresses[index];
        }

        @Override
        public int size() {
            return addresses.length;
        }

        @Override
        public int indexOf(Object o) {
            if (o instanceof Long address) {
                int index = Arrays.binarySearch(addresses, address);
                return index >= 0 ? index : -1;
            }
            return -1;
        }

        @Override
        public int lastIndexOf(Object o) {
            return indexOf(o);
        }

        @Override
        public boolean contains(Object o) {
            return indexOf(o) >= 0;
        }
    }

    @SafeVarargs
    private static List<Instruction> concat(List<Instruction>... lists) {
        int size = 0;
        for (List<Instruction> list : lists) {
            size += list.size();
        }
        List<Instruction> all = new ArrayList<>(size);
        for (List<Instruction> list : lists) {
            all.addAll(list);
        }
        return all;
    }

    private static Map<String, String> rules() {
        Map<String, String> rules = new LinkedHashMap<>();
        rules.put("LongDependencyChain", "a chain of instructions that must run one after another; loop-carried, "
                + "every iteration waits for the previous one's result, so the loop runs no faster than the chain's latency; "
                + "through memory, a value stored and loaded again next iteration (a field updated across a call, "
                + "hist[x]++ with repeated keys) adds store forwarding's latency to the cycle");
        rules.put("NotUnrolledLoop", "a hot loop handling one element per iteration: C2 didn't unroll it, often "
                + "because of a call that wasn't inlined or a loop it couldn't treat as counted");
        rules.put("PointerChasing", "each iteration loads the address the next one loads from (node = node.next): "
                + "serialised on load latency, and on cache misses");
        rules.put("FailedCheck", "an explicit null or range check: one that failed and was recompiled to branch to "
                + "a throw, or a range check left in a loop as an uncommon trap");
        rules.put("UnpredictableBranch", "branches on loaded data whose targets get the samples a misprediction "
                + "leaves: the data's pattern defeats the branch predictor");
        rules.put("MegamorphicCall", "a virtual or interface call dispatched through a vtable or itable stub: too "
                + "many receiver types to inline");
        rules.put("InterpretedCall", "a call into the interpreter: the callee has no compiled code (not compiled "
                + "yet, deoptimised, excluded, or not compilable), so each call goes through a C2I adapter and the "
                + "callee runs interpreted, its time outside this method");
        rules.put("NotEntrant", "the compilation was made not entrant after it was compiled: HotSpot wrote a "
                + "branch to a stub over its entry, so new calls go to the method's current code (a higher tier's "
                + "compilation replacing C1 code, or C2 code deoptimised or recompiled); the code shown is the "
                + "compilation as it was before it was marked, and its samples were taken while it still ran");
        rules.put("MissedVectorisation", "an unrolled loop doing the same scalar work on adjacent elements where "
                + "SIMD could, often because arrays at different offsets might alias");
        rules.put("MissedReductionVectorisation", "an unrolled reduction (sum, and, or, xor, multiply) combining "
                + "elements into one accumulator one at a time, a serial chain, where SIMD lanes or several "
                + "accumulators could combine them independently");
        rules.put("FetchInLoop", "atomic or ordered memory accesses (atomics, volatiles, fences) on every iteration, "
                + "which can't overlap and stall on contended cache lines");
        rules.put("AllocationInLoop", "heap allocation on every iteration (boxing, new objects or arrays): "
                + "allocation and later GC work");
        rules.put("CardMark", "the Serial/Parallel GC card mark after every reference store: an extra store into a "
                + "card table that threads storing nearby share");
        rules.put("G1PostBarrier", "G1's post-write barrier running past its region filter (references stored "
                + "across regions, old to young): a fence and card work per store");
        rules.put("LowIpc", "the method's hot code (its hottest innermost loop, or the method from its entry) "
                + "issues fewer than 2 instructions a cycle, whichever sampled path it takes, on a model of the recording's core (LLVM's costs, every "
                + "load hitting L1, a loop's iterations overlapped, branches predicted): its instructions wait for "
                + "one another, across iterations too, or for a busy unit; `gantt` shows one iteration");
        rules.put("PrePostLoop", "a vectorised loop spends much of its time in the loops C2 compiles around "
                + "it: the scalar pre-loop, run before the vector main loop starts, and the post-loops (a vector "
                + "drain loop, then a scalar one) that finish the elements left over; the loop's trip counts are "
                + "short, so few elements go through the vector code and the cost per element is several times "
                + "a long array's");
        rules.put("RegisterSpill", "a hot loop's values don't fit in registers: C2 spills them to stack slots or "
                + "parks them in floating point registers no floating point instruction uses, and moves them back, "
                + "because the loop keeps more values than there are registers (register pressure) or because it "
                + "makes a call, across which compiled code keeps nothing in registers, so values live across it "
                + "stay in stack slots (the stores just before a call and loads just after it, the calling "
                + "convention's saves and restores, aren't counted); costly when the spills "
                + "take a large share of the loop's samples or sit on the cycle each iteration waits for (a "
                + "store-to-load round trip through a stack slot, or moves out and back)");
        rules.put("StackSpill", "a register's value C2 stored to a stack slot (a spill) and loaded back (a "
                + "reload) where the samples land: the reload and the instructions depending on it, a few "
                + "dependencies on, hold a large share of the method's samples, so waiting for the reload may be "
                + "the cost; spilled for register pressure (no call between the spill and the reload: more values "
                + "live there than registers) or kept across a call (compiled code keeps nothing in registers "
                + "across one); samples on a dependent may be its own work, so it is a potential cause");
        rules.put("SlowInstruction", "instructions costing far more than those around them on the recording's core "
                + "(division, square root, some shuffles), with where their samples land and what bounds the loop: "
                + "its carried cycle's latency, or the execution unit they occupy (LLVM's model of the core)");
        return Collections.unmodifiableMap(rules);
    }

    // Describes findings, with addresses as offsets from the method's first instruction.
    private record Describer(long base) {
        String at(Instruction instruction) {
            return offset(instruction.address());
        }

        String offset(long address) {
            return "+0x" + Long.toHexString(address - base);
        }

        // "+0x90 lsl, +0x94 sub, ..." for at most `limit` instructions.
        String list(List<Instruction> instructions, int limit) {
            String listed = instructions.stream().limit(limit)
                    .map(instruction -> at(instruction) + " " + instruction.mnemonic())
                    .collect(Collectors.joining(", "));
            return instructions.size() > limit ? listed + ", ... (" + instructions.size() + " in all)" : listed;
        }

        String percent(long part, long whole) {
            return String.format(Locale.ROOT, "%.0f%%", whole == 0 ? 0.0 : 100.0 * part / whole);
        }

        String chain(DependencyChain chain) {
            if (chain.carriedMemory().isPresent()) {
                DependencyChain.CarriedMemory memory = chain.carriedMemory().get();
                return String.format(Locale.ROOT,
                        "loop %s: recurrence of %s carried through memory at %s%s (%s): %s; %d "
                                + "of the loop's %d samples on its %d instructions",
                        offset(chain.loopHeader().orElse(base)), chain.criticalPathLength() == 1 ? "1 instruction"
                                : chain.criticalPathLength() + " dependent instructions", memory.address(),
                        memory.indexed() ? " when its indexes repeat" : "", list(chain.criticalPath(), 6),
                        memory.indexed()
                                ? "an update of the element the last one updated waits for its store to be forwarded"
                                : "each iteration loads what the last one stored, waiting for the store to be forwarded",
                        chain.samples(), chain.spanSamples(), chain.length());
            }
            if (chain.kind() == DependencyChain.Kind.LOOP_CARRIED) {
                return String.format(Locale.ROOT,
                        "loop %s: recurrence of %d dependent instructions carried in %s (%s); %d of the loop's %d "
                                + "samples on its %d instructions",
                        offset(chain.loopHeader().orElse(base)), chain.criticalPathLength(),
                        chain.carriedRegister().orElse("?"), list(chain.criticalPath(), 6), chain.samples(),
                        chain.spanSamples(), chain.length());
            }
            // The commonest finding (most are minor): concatenated, as String.format would
            // give it, without parsing the format.
            List<Instruction> path = chain.criticalPath();
            return at(path.get(0)) + ".." + at(path.get(path.size() - 1)) + ": straight-line chain of "
                    + chain.criticalPathLength() + " dependent instructions; " + chain.samples() + " of the span's "
                    + chain.spanSamples() + " samples on it";
        }

        String notUnrolled(NotUnrolledLoop loop) {
            String calls = loop.calls().isEmpty() ? "no calls"
                    : "calls " + loop.calls().stream().map(call -> at(call) + " " + call.text())
                            .collect(Collectors.joining(", "));
            return String.format(Locale.ROOT, "loop %s (%d instructions, %d samples): one element per iteration, "
                            + "induction variable %s steps by %d (%s); %s",
                    offset(loop.header()), loop.length(), loop.samples(), loop.inductionVariable(), loop.step(),
                    loop.wide() ? "64-bit" : "32-bit", calls);
        }

        String pointerChase(PointerChase chase) {
            return String.format(Locale.ROOT, "loop %s (%d samples): pointer carried in %s through %d dependent "
                            + "load(s) per iteration (%s), %d further dereference(s); %d samples (%s) on the chase "
                            + "and what uses it",
                    offset(chase.loopHeader()), chase.samples(), chase.carriedRegister(), chase.loads().size(),
                    list(chase.loads(), 4), chase.dereferences().size(), chase.chaseSamples(),
                    percent(chase.chaseSamples(), chase.samples()));
        }

        String failedCheck(FailedCheck check) {
            String kind = check.kind() == FailedCheck.Kind.NULL_CHECK ? "null check" : "range check";
            String failure;
            if (check.failure() == FailedCheck.Failure.THROW) {
                failure = "branches to a throw at " + offset(check.failurePath()) + " (it has failed before)";
            } else {
                int reason = check.trapReason().orElse(-1);
                failure = "uncommon trap at " + offset(check.failurePath()) + " (reason " + reason
                        + (reason == 3 ? " range_check" : "") + ", action " + check.trapAction().orElse(-1) + ")";
            }
            return String.format(Locale.ROOT, "%s %s, %d check(s) (%s)%s; %d samples on the checked code",
                    kind, failure, check.checks().size(), list(check.checks(), 4),
                    check.inLoop() ? " in a loop" : "", check.samples());
        }

        String unpredictable(UnpredictableBranches found) {
            List<Instruction> branchList = found.branches().stream().map(UnpredictableBranches.Branch::branch).toList();
            return String.format(Locale.ROOT, "loop %s (%d samples): %d branch(es) on loaded data (%s); %d samples "
                            + "(%s) land where mispredictions would",
                    offset(found.loopHeader()), found.samples(), branchList.size(), list(branchList, 4),
                    found.landingSamples(), percent(found.landingSamples(), found.samples()));
        }

        String interpreted(InterpretedCall call) {
            String stub = call.stub().isEmpty() ? ""
                    : " and its stub " + offset(call.stub().get(0).address()) + "-"
                            + offset(call.stub().get(call.stub().size() - 1).address());
            return String.format(Locale.ROOT, "call %s %s goes into the interpreter: %d samples on the call%s, %s of %s",
                    at(call.call()), call.call().text(), call.samples(), stub, percent(call.samples(), call.loopSamples()),
                    call.inLoop() ? "loop " + offset(call.loopHeader()) + "'s" : "the method's");
        }

        String prePost(PrePostLoops found) {
            List<String> parts = new ArrayList<>();
            for (PrePostLoops.Edge edge : found.preLoops()) {
                parts.add(String.format(Locale.ROOT, "pre-loop %s %d", offset(edge.header()), edge.samples()));
            }
            for (PrePostLoops.Edge edge : found.postLoops()) {
                parts.add(String.format(Locale.ROOT, "post-loop %s%s %d", offset(edge.header()),
                        edge.vector() ? " (vectorised)" : "", edge.samples()));
            }
            return String.format(Locale.ROOT, "loop %s (vectorised): %d of %d samples (%s) are in its pre- and "
                            + "post-loops, %d in the loop itself (%s): short trip counts, few elements per call go "
                            + "through the vector loop",
                    offset(found.mainHeader()), found.edgeSamples(), found.totalSamples(),
                    percent(found.edgeSamples(), found.totalSamples()), found.mainSamples(), String.join(", ", parts));
        }

        String spills(RegisterSpills found) {
            List<String> parts = new ArrayList<>();
            if (!found.stackSpills().isEmpty() || !found.stackReloads().isEmpty()) {
                parts.add(String.format(Locale.ROOT, "%d stack spill(s) and %d reload(s)", found.stackSpills().size(),
                        found.stackReloads().size()));
            }
            if (!found.vectorSpills().isEmpty() || !found.vectorReloads().isEmpty()) {
                parts.add(String.format(Locale.ROOT, "%d move(s) into floating point registers and %d back, used by "
                        + "no floating point instruction", found.vectorSpills().size(), found.vectorReloads().size()));
            }
            String cause = found.aroundCall() && found.registerPressure()
                    ? "register pressure, and values kept in stack slots across the loop's call"
                    : found.aroundCall() ? "values kept in stack slots across the loop's call" : "register pressure";
            String carried = found.carried().isEmpty() ? ""
                    : "; on the carried cycle: " + list(found.carried(), 4)
                            + (found.carried().stream().anyMatch(found.stackSpills()::contains)
                                    ? " (a store-to-load round trip through a stack slot each iteration)"
                                    : " (moved out to a floating point register and back each iteration)");
            return String.format(Locale.ROOT, "loop %s (%d samples): %s, %s; %d samples (%s) on the reloads and "
                            + "the instruction after each%s",
                    offset(found.loopHeader()), found.loopSamples(), String.join(", ", parts), cause,
                    found.spillSamples(), percent(found.spillSamples(), found.loopSamples()), carried);
        }

        String stackSpill(StackSpill found, long methodSamples) {
            String registers = String.join(", ", found.registers());
            String reason = found.reason() == StackSpill.Reason.REGISTER_PRESSURE
                    ? "register pressure: no call comes between it and a reload"
                    : found.call().map(call -> "kept across the call at " + at(call) + " " + call.text())
                            .orElse("kept across a call");
            List<String> reloads = new ArrayList<>();
            for (StackSpill.Reload reload : found.reloads()) {
                if (reloads.size() == 3) {
                    reloads.add("... (" + found.reloads().size() + " in all)");
                    break;
                }
                reloads.add(String.format(Locale.ROOT, "%s %s (%d)", at(reload.reload()), reload.reload().mnemonic(),
                        reload.samples()));
            }
            String spills = found.spills().stream().map(this::at).collect(Collectors.joining(", "));
            return String.format(Locale.ROOT, "%s spilled to the stack at offset 0x%x (%d bytes) at %s (%s), reloaded "
                            + "at %s: %d samples (%s of the method's) on the reloads and the instructions within %d "
                            + "dependencies of them",
                    registers, found.slot().offset(), found.slot().length(), spills, reason,
                    String.join(", ", reloads), found.samples(), percent(found.samples(), methodSamples),
                    found.dependentSteps());
        }

        String notEntrant(NotEntrant found, MethodRecord method) {
            String why = method.compLevel() >= 1 && method.compLevel() <= 3
                    ? "C1 code is made not entrant when a higher tier's compilation replaces it"
                    : method.compLevel() == 4
                            ? "C2 code is made not entrant when it is deoptimised (an assumption it was compiled "
                                    + "under failed) or recompiled"
                            : "made not entrant when replaced or deoptimised";
            return String.format(Locale.ROOT, "%s code, compile id %d, made not entrant: its entry at %s is now "
                            + "%s, a jump to a stub; %s. Shown as compiled, before it was marked; its %d samples were "
                            + "taken while it ran",
                    ProfileListing.tier(method.compLevel()), method.compileId(), at(found.entry()), found.entry().text(),
                    why, method.count());
        }

        String megamorphic(MegamorphicCall call) {
            return String.format(Locale.ROOT, "call %s %s dispatches through a stub: %d samples, %s of %s",
                    at(call.call()), call.call().text(), call.samples(), percent(call.samples(), call.loopSamples()),
                    call.inLoop() ? "loop " + offset(call.loopHeader()) + "'s" : "the method's");
        }

        String missedVectorisation(MissedVectorisation missed) {
            return String.format(Locale.ROOT, "loop %s (%d samples): %d scalar copies of [%s] on %d-byte elements "
                            + "per iteration, not vectorised",
                    offset(missed.header()), missed.samples(), missed.lanes(), mnemonics(missed.operations()),
                    missed.elementSize());
        }

        String missedReduction(MissedReductionVectorisation missed) {
            String operations = missed.elementOperations().isEmpty() ? ""
                    : ", each element computed with [" + mnemonics(missed.elementOperations()) + "]";
            return String.format(Locale.ROOT, "loop %s (%d samples): %d elements of %d byte(s) per iteration reduced "
                            + "one after another with %s into %s (%s)%s",
                    offset(missed.header()), missed.samples(), missed.lanes(), missed.elementSize(), missed.operation(),
                    missed.carriedRegister(), list(missed.reductions(), 4), operations);
        }

        String fetchInLoop(FetchInLoop fetch) {
            String accesses = fetch.accesses().stream().limit(4)
                    .map(access -> at(access.instruction()) + " " + access.instruction().mnemonic() + " "
                            + access.ordering())
                    .collect(Collectors.joining(", "));
            if (fetch.accesses().size() > 4) {
                accesses += ", ...";
            }
            return String.format(Locale.ROOT, "loop %s (%d samples): %d atomic or ordered access(es) (%s); %d "
                            + "samples (%s) on or just after them",
                    offset(fetch.header()), fetch.samples(), fetch.accesses().size(), accesses,
                    fetch.accessSamples(), percent(fetch.accessSamples(), fetch.samples()));
        }

        String allocation(AllocationInLoop loop) {
            String allocations = loop.allocations().stream().limit(4)
                    .map(allocation -> (allocation.size().isPresent() ? allocation.size().getAsLong() + " bytes"
                            : "computed size") + " at " + at(allocation.store()))
                    .collect(Collectors.joining(", "));
            return String.format(Locale.ROOT, "loop %s (%d samples): %d inline allocation(s) (%s); %d samples "
                            + "(%s) on allocating and initialising",
                    offset(loop.header()), loop.samples(), loop.allocations().size(), allocations,
                    loop.allocationSamples(), percent(loop.allocationSamples(), loop.samples()));
        }

        String cardMark(CardMarkInLoop loop) {
            long conditional = loop.marks().stream().filter(CardMarkInLoop.CardMark::conditional).count();
            return String.format(Locale.ROOT, "loop %s (%d samples): %d card mark(s)%s after reference stores (%s); "
                            + "%d samples (%s) on the barriers",
                    offset(loop.header()), loop.samples(), loop.marks().size(),
                    conditional == loop.marks().size() ? ", checked first" : conditional == 0 ? "" : ", some checked",
                    list(loop.marks().stream().map(CardMarkInLoop.CardMark::referenceStore).toList(), 4),
                    loop.barrierSamples(), percent(loop.barrierSamples(), loop.samples()));
        }

        String g1Barrier(G1PostBarrierInLoop loop) {
            String regions = loop.barriers().stream().map(barrier -> (barrier.regionSize() >> 20) + " MiB")
                    .distinct().collect(Collectors.joining(", "));
            return String.format(Locale.ROOT, "loop %s (%d samples): %d post-barrier(s) after reference stores (%s), "
                            + "regions of %s; %d samples (%s) past the region filter",
                    offset(loop.header()), loop.samples(), loop.barriers().size(),
                    list(loop.barriers().stream().map(G1PostBarrierInLoop.Barrier::referenceStore).toList(), 4),
                    regions, loop.barrierSamples(), percent(loop.barrierSamples(), loop.samples()));
        }

        String lowIpc(InferredIpc ipc) {
            return String.format(Locale.ROOT, "%s (%d samples): inferred IPC %s%s, on a core dispatching %d a cycle%s",
                    ipc.inLoop() ? "loop " + offset(ipc.header()) : "the method from its entry", ipc.samples(),
                    amounts(ipc), ipc.overlapped() ? " per iteration, iterations overlapped" : "", ipc.dispatchWidth(),
                    repeated(ipc));
        }

        String slow(SlowInstructions found) {
            // Each kind of slow instruction once: "4 sdiv (latency 10, 1 per 10 cycles) at +0xb4, ...".
            Map<String, List<SlowInstructions.Slow>> kinds = new LinkedHashMap<>();
            for (SlowInstructions.Slow slow : found.instructions()) {
                kinds.computeIfAbsent(slow.instruction().mnemonic(), k -> new ArrayList<>()).add(slow);
            }
            String instructions = kinds.values().stream().map(same -> {
                SlowInstructions.Slow first = same.get(0);
                return String.format(Locale.ROOT, "%d %s (latency %d, 1 per %s cycles) at %s", same.size(),
                        first.instruction().mnemonic(), first.latency(), cycles(first.cost().reciprocalThroughput()),
                        same.stream().map(SlowInstructions.Slow::instruction)
                                .sorted(Comparator.comparingLong(Instruction::address)).limit(4).map(this::at)
                                .collect(Collectors.joining(", ")) + (same.size() > 4 ? ", ..." : ""));
            }).collect(Collectors.joining("; "));
            String where = found.inLoop() ? "loop " + offset(found.header()) : "outside loops";
            String bound;
            if (!found.inLoop()) {
                bound = String.format(Locale.ROOT, "%s cycles on %s", cycles(found.unitCycles()), found.busiestUnit());
            } else if (found.recurrenceLatency() >= found.unitCycles() && found.recurrenceLatency() >= found.dispatchCycles()) {
                int onCycle = found.instructions().stream().filter(SlowInstructions.Slow::onRecurrence)
                        .mapToInt(SlowInstructions.Slow::latency).sum();
                bound = String.format(Locale.ROOT, "latency-bound: the cycle carried in %s takes %d cycles per "
                                + "iteration, %d of them in slow instructions", found.recurrenceRegister(),
                        found.recurrenceLatency(), onCycle);
            } else if (found.unitCycles() >= found.dispatchCycles()) {
                Map<String, Double> slowPressure = new HashMap<>();
                for (SlowInstructions.Slow slow : found.instructions()) {
                    slow.cost().pressure().forEach((unit, cycles) -> slowPressure.merge(unit, cycles, Double::sum));
                }
                bound = String.format(Locale.ROOT, "throughput-bound: %s is busy %s cycles per iteration, %s of them "
                                + "for slow instructions (carried cycle %d)", found.busiestUnit(),
                        cycles(found.unitCycles()), cycles(slowPressure.getOrDefault(found.busiestUnit(), 0.0)),
                        found.recurrenceLatency());
            } else {
                bound = String.format(Locale.ROOT, "dispatch-bound: %s cycles per iteration", cycles(found.dispatchCycles()));
            }
            return String.format(Locale.ROOT, "%s (%d samples): %s; %d samples (%s) on them and just after; %s",
                    where, found.samples(), instructions, found.slowSamples(), percent(found.slowSamples(), found.samples()),
                    bound);
        }

        private static String cycles(double cycles) {
            return cycles == Math.rint(cycles) ? Long.toString((long) cycles) : String.format(Locale.ROOT, "%.2f", cycles);
        }

        private static String mnemonics(List<Instruction> instructions) {
            return instructions.stream().map(Instruction::mnemonic).collect(Collectors.joining(", "));
        }
    }
}
