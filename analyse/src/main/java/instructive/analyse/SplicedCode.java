package instructive.analyse;

import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * A compiled method with the HotSpot stubs it calls spliced in, as if inlined: each call
 * into a stub (an intrinsic, {@code arrayof_jint_disjoint_arraycopy} for
 * {@code System.arraycopy}) continues at a copy of the stub's code, and the copy's returns
 * continue after the call. Stubs calling stubs ({@code copy_byte_f}) are spliced into
 * their copies in turn, up to {@link #MAX_DEPTH} deep. Its {@link #controlFlow()} is a
 * {@link ControlFlowGraph} like any method's, so loops in the stubs are loops of the method,
 * and an {@link IssueSchedule} of it charts the stubs' instructions where the method runs
 * them.
 *
 * <p>The method's instructions come first, at their own addresses; each copy follows, in
 * the order spliced, at addresses of its own past the method's end (16-byte aligned), so
 * that two copies of one stub, at two calls, are distinct instructions. A copy's branches
 * within its stub are moved with it (its calls aren't: they name the stubs they call); a copy keeps its stub's bytes, so costs are the
 * stub's. {@link #stubAddress(int)} gives an instruction's address in its stub, and
 * {@link #location} names it ({@code copy_byte_f+0x20}).
 *
 * <p>Samples: the agent counts a sample in a stub at the compiled call that reached it,
 * and keeps where in the stubs each call's samples landed. {@link #samples} moves those
 * from the call to the copies' instructions.
 */
public final class SplicedCode {

    /** How deep stubs called from stubs are spliced. */
    public static final int MAX_DEPTH = 3;
    /** The most instructions spliced into one method; calls past it stay calls. */
    public static final int MAX_SPLICED_INSTRUCTIONS = 16384;

    private static final int ALIGNMENT = 16;

    /** A stub's code, decoded at the stub's own addresses. */
    public record StubCode(String name, long address, int length, List<Instruction> instructions) {
        public StubCode {
            instructions = List.copyOf(instructions);
        }

        public boolean contains(long pc) {
            return pc >= address && pc < address + length;
        }
    }

    /** Finds the code of the stub starting at an address. */
    @FunctionalInterface
    public interface StubSource {
        Optional<StubCode> stubAt(long address);
    }

    /**
     * A copy of a stub spliced in at a call.
     *
     * @param call   the index of the call
     * @param parent the copy the call is in, or -1 for a call in the method
     * @param depth  1 for a stub the method calls, 2 for one that stub calls...
     * @param first  the index of the copy's first instruction
     * @param end    the index after its last
     * @param base   the copy's address: its first instruction's
     */
    public record Splice(int call, int parent, int depth, StubCode stub, int first, int end, long base) {
        public boolean contains(int index) {
            return index >= first && index < end;
        }
    }

    /**
     * Samples taken in a stub on behalf of a call in the method: {@code count} at
     * {@code stubPc}, the stub code's own address, for the call instruction holding the
     * byte at {@code call}, reached through the call holding the byte at {@code via} in the
     * stub that call entered (0 if none was seen), which picks the copy when that stub
     * calls the stub holding the PC from more than one place.
     */
    public record StubSample(long call, long stubPc, long via, long count) {
        /** Samples reached through no call in an outer stub that the agent saw. */
        public StubSample(long call, long stubPc, long count) {
            this(call, stubPc, 0, count);
        }
    }

    private final List<Instruction> instructions;
    private final int methodLength;
    private final List<Splice> splices;
    private final int[] spliceOf;
    private final ControlFlowGraph controlFlow;

    private SplicedCode(List<Instruction> instructions, int methodLength, List<Splice> splices, int[] segmentEnds,
            Map<Integer, Integer> continuations) {
        int[] continuing = new int[instructions.size()];
        java.util.Arrays.fill(continuing, -1);
        continuations.forEach((from, to) -> continuing[from] = to);
        this.instructions = List.copyOf(instructions);
        this.methodLength = methodLength;
        this.splices = List.copyOf(splices);
        this.spliceOf = new int[instructions.size()];
        java.util.Arrays.fill(spliceOf, -1);
        for (int s = 0; s < splices.size(); s++) {
            for (int i = splices.get(s).first(); i < splices.get(s).end(); i++) {
                spliceOf[i] = s;
            }
        }
        this.controlFlow = ControlFlowGraph.of(this.instructions, segmentEnds, continuing);
    }

    /**
     * {@code method}'s instructions (in address order) with every call whose target
     * {@code targets} resolves to a stub {@code stubs} has the code of spliced in.
     */
    public static SplicedCode of(List<Instruction> method, CallTargetModel targets, StubSource stubs) {
        List<Instruction> code = new ArrayList<>(method);
        List<Splice> splices = new ArrayList<>();
        List<Integer> segmentEnds = new ArrayList<>();
        segmentEnds.add(method.size());
        Map<Integer, Integer> continuations = new HashMap<>();
        long next = method.isEmpty() ? 0 : align(end(method.get(method.size() - 1)));
        // Calls to splice: (index, the copy it is in or -1, depth of what it calls), in
        // order, so copies of the method's stubs come before the stubs they call.
        Deque<int[]> calls = new ArrayDeque<>();
        enqueueCalls(code, 0, method.size(), -1, 1, calls);
        int spliced = 0;
        while (!calls.isEmpty()) {
            int[] call = calls.poll();
            int index = call[0];
            int parent = call[1];
            int depth = call[2];
            int segmentStart = parent < 0 ? 0 : splices.get(parent).first();
            int segmentEnd = parent < 0 ? method.size() : splices.get(parent).end();
            OptionalLong target = targets.target(code, segmentStart, index);
            if (target.isEmpty()) {
                continue;
            }
            Optional<StubCode> found = stubs.stubAt(target.getAsLong());
            if (found.isEmpty() || found.get().instructions().isEmpty()
                    || found.get().instructions().get(0).address() != found.get().address()
                    || spliced + found.get().instructions().size() > MAX_SPLICED_INSTRUCTIONS) {
                continue;
            }
            StubCode stub = found.get();
            int first = code.size();
            long base = next;
            for (Instruction instruction : stub.instructions()) {
                code.add(relocate(instruction, stub, base));
            }
            int end = code.size();
            spliced += end - first;
            next = align(Math.max(base + stub.length(), end(code.get(end - 1))));
            segmentEnds.add(end);
            int splice = splices.size();
            splices.add(new Splice(index, parent, depth, stub, first, end, base));
            continuations.put(index, first);
            if (index + 1 < segmentEnd) {
                for (int i = first; i < end; i++) {
                    if (code.get(i).kind() == InstructionKind.RETURN) {
                        continuations.put(i, index + 1);
                    }
                }
            }
            if (depth < MAX_DEPTH) {
                enqueueCalls(code, first, end, splice, depth + 1, calls);
            }
        }
        return new SplicedCode(code, method.size(), splices, segmentEnds.stream().mapToInt(Integer::intValue).toArray(),
                continuations);
    }

    private static void enqueueCalls(List<Instruction> code, int from, int to, int parent, int depth, Deque<int[]> calls) {
        for (int i = from; i < to; i++) {
            InstructionKind kind = code.get(i).kind();
            if (kind == InstructionKind.CALL || kind == InstructionKind.INDIRECT_CALL) {
                calls.add(new int[] {i, parent, depth});
            }
        }
    }

    // The instruction moved to the copy at `base`, with a branch within the stub moved too.
    // A call keeps its target, the stub it calls, which is spliced in by its own address.
    private static Instruction relocate(Instruction instruction, StubCode stub, long base) {
        long shift = base - stub.address();
        OptionalLong target = instruction.branchTarget();
        boolean branch = instruction.kind() == InstructionKind.BRANCH
                || instruction.kind() == InstructionKind.CONDITIONAL_BRANCH;
        if (branch && target.isPresent() && stub.contains(target.getAsLong())) {
            target = OptionalLong.of(target.getAsLong() + shift);
        }
        return instruction.relocated(instruction.address() + shift, target);
    }

    private static long end(Instruction instruction) {
        return instruction.address() + instruction.length();
    }

    private static long align(long address) {
        return (address + ALIGNMENT - 1) & -ALIGNMENT;
    }

    /** The method's instructions, then the copies'. */
    public List<Instruction> instructions() {
        return instructions;
    }

    /** How many of {@link #instructions()} are the method's own: the first ones. */
    public int methodLength() {
        return methodLength;
    }

    /** The copies, in the order spliced: those at the method's calls first. */
    public List<Splice> splices() {
        return splices;
    }

    /** The control flow through the method and the copies. */
    public ControlFlowGraph controlFlow() {
        return controlFlow;
    }

    /**
     * The method's own hottest innermost loop, or -1 if none of its loops has samples: of
     * the loops whose header is in the method's code, one with no other such loop inside
     * it but cold ones ({@link IssueSchedule#hottestLoop}), with most samples (the stubs
     * spliced into it included). Loops in the stubs aren't
     * the user's code, so {@code gantt} doesn't choose them unless asked.
     */
    public int hottestMethodLoop(long[] samples) {
        return IssueSchedule.hottestLoop(controlFlow, samples,
                loop -> controlFlow.blocks().get(controlFlow.loops().get(loop).header()).start() < methodLength);
    }

    /** The copy an instruction is in, if it isn't the method's. */
    public Optional<Splice> spliceAt(int index) {
        return spliceOf[index] < 0 ? Optional.empty() : Optional.of(splices.get(spliceOf[index]));
    }

    /**
     * Whether the instruction at {@code index} is in the copy {@code splice} (an index into
     * {@link #splices()}) or a copy spliced into it.
     */
    public boolean within(int index, int splice) {
        for (int s = spliceOf[index]; s >= 0; s = splices.get(s).parent()) {
            if (s == splice) {
                return true;
            }
        }
        return false;
    }

    /** Where an instruction is in its own code: the method's address, or its stub's. */
    public long stubAddress(int index) {
        Instruction instruction = instructions.get(index);
        return spliceOf[index] < 0 ? instruction.address() : instruction.address() - splices.get(spliceOf[index]).base()
                + splices.get(spliceOf[index]).stub().address();
    }

    /**
     * An instruction's location for people: its offset from {@code methodBase} for the
     * method's ({@code +0xec}), the stub's name and the offset in it for a copy's
     * ({@code copy_byte_f+0x20}).
     */
    public String location(int index, long methodBase) {
        Optional<Splice> splice = spliceAt(index);
        if (splice.isEmpty()) {
            return String.format(Locale.ROOT, "+0x%x", instructions.get(index).address() - methodBase);
        }
        return String.format(Locale.ROOT, "%s+0x%x", splice.get().stub().name(),
                instructions.get(index).address() - splice.get().base());
    }

    /** The index of the instruction at {@code address}, or -1. */
    public int indexOf(long address) {
        int index = indexHolding(address, 0, instructions.size());
        return index >= 0 && instructions.get(index).address() == address ? index : -1;
    }

    /**
     * The calls leading to a copy's instruction, outermost first, as locations: the
     * method's call, then each stub's ({@code +0xec}, {@code arrayof_jint_disjoint_arraycopy+0xe0}).
     */
    public List<String> callPath(int index, long methodBase) {
        List<String> path = new ArrayList<>();
        for (int s = spliceOf[index]; s >= 0; s = splices.get(s).parent()) {
            path.add(0, location(splices.get(s).call(), methodBase));
        }
        return path;
    }

    /**
     * Samples per instruction: the method's own ({@code methodSamples}, one per method
     * instruction), with each stub sample moved from its call to the instruction holding
     * its PC in the copy spliced there, or in the copies of the stubs that copy calls: the
     * first in splicing order whose stub holds the PC and that was reached through the
     * sample's {@code via} (the copy spliced at that call in the call's own copy, or one
     * inside it), else, with no via or one that leads elsewhere (a stale one), the first
     * whose stub holds the PC. A sample that has no copy to go to, a call that wasn't
     * spliced or a PC in a stub that wasn't, stays at its call.
     */
    public long[] samples(long[] methodSamples, List<StubSample> stubSamples) {
        long[] samples = new long[instructions.size()];
        System.arraycopy(methodSamples, 0, samples, 0, Math.min(methodSamples.length, methodLength));
        for (StubSample stubSample : stubSamples) {
            int call = indexHolding(stubSample.call(), 0, methodLength);
            if (call < 0) {
                continue;
            }
            int at = placeInCopies(call, stubSample.stubPc(), stubSample.via());
            if (at >= 0) {
                long moved = Math.min(stubSample.count(), samples[call]);
                samples[call] -= moved;
                samples[at] += stubSample.count();
            }
        }
        return samples;
    }

    // The index of the instruction holding `pc` in the copies spliced at `call` and below:
    // the first reached through `via`, else the first.
    private int placeInCopies(int call, long pc, long via) {
        int chosen = -1;
        for (int s = 0; s < splices.size(); s++) {
            Splice splice = splices.get(s);
            if (splice.stub().contains(pc) && calledFrom(s, call)) {
                if (via != 0 && reachedThrough(s, via)) {
                    chosen = s;
                    break;
                }
                if (chosen < 0) {
                    chosen = s;
                }
            }
        }
        if (chosen < 0) {
            return -1;
        }
        Splice splice = splices.get(chosen);
        return indexHolding(pc - splice.stub().address() + splice.base(), splice.first(), splice.end());
    }

    // Whether the copy `splice`, or a copy it is inside, was spliced at the call holding the
    // byte at `via` (a stub's own address) in the copy spliced at the method's call.
    private boolean reachedThrough(int splice, long via) {
        for (int s = splice; splices.get(s).parent() >= 0; s = splices.get(s).parent()) {
            if (splices.get(splices.get(s).parent()).parent() < 0) {
                int at = splices.get(s).call();
                long address = stubAddress(at);
                return via >= address && via < address + instructions.get(at).length();
            }
        }
        return false;
    }

    // Whether the copy `splice` was spliced at the method's `call`, directly or below it.
    private boolean calledFrom(int splice, int call) {
        int s = splice;
        while (splices.get(s).parent() >= 0) {
            s = splices.get(s).parent();
        }
        return splices.get(s).call() == call;
    }

    // The index in [from, to) of the instruction holding the byte at `address`, or -1.
    private int indexHolding(long address, int from, int to) {
        int low = from;
        int high = to - 1;
        while (low <= high) {
            int mid = (low + high) >>> 1;
            Instruction instruction = instructions.get(mid);
            if (address < instruction.address()) {
                high = mid - 1;
            } else if (address >= end(instruction)) {
                low = mid + 1;
            } else {
                return mid;
            }
        }
        return -1;
    }
}
