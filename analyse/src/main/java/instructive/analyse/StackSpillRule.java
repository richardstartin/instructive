package instructive.analyse;

import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import instructive.disassemble.MemoryAccess;
import instructive.disassemble.RegisterModel;
import instructive.disassemble.RegisterUsage;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.ToLongFunction;

/**
 * Reports stack spills whose reloads are where the samples land: each reload is traced back
 * to the stores of its slot that reach it, and a spill is reported when the samples on its
 * reloads and on the instructions depending on them, up to {@code dependentSteps}
 * dependencies on, are at least {@code minimumShare} of the method's. The reload's
 * consumers wait for it, so a stall on a reload (the store not yet forwarded, the slot's
 * line evicted) is sampled on them; samples there make the spill a potential cause.
 *
 * <p>Spills and reloads are paired along the paths the samples show are taken
 * ({@link TakenPaths}), round loops too, so a value spilled before a loop and reloaded in
 * every iteration, or spilled at the end of one iteration and reloaded in the next, is
 * paired. Slots are the bytes at a constant offset from the stack pointer, the whole method
 * over: an instruction that moves the stack pointer otherwise (the prologue's
 * {@code sub sp}) or stores at an offset that can't be told ends every slot, and a push
 * and its pop (a call into the VM saving registers, {@code stp x1, x3, [sp, #-0x50]!} ...
 * {@code ldp x1, x3, [sp], #0x50}) and the accesses between them in their block are left
 * out, their offsets not being the frame's. The frame record ({@code stp x29, x30}) isn't
 * a spill.
 *
 * <p>The reason is the register allocator's: when no call comes between a spill and a
 * reload on some path, it ran out of registers there ({@link StackSpill.Reason#REGISTER_PRESSURE});
 * when every path goes through a call, the value was kept across it
 * ({@link StackSpill.Reason#CALL}), since compiled code keeps nothing in registers across
 * a call. Without samples, every spill with a reload is reported.
 */
public final class StackSpillRule {

    /** The default number of dependencies on from a reload whose samples count. */
    public static final int DEFAULT_DEPENDENT_STEPS = 4;

    /** The default share of the method's samples a spill's reloads and their dependents need. */
    public static final double DEFAULT_MINIMUM_SHARE = 0.05;

    // The widest access a slot is named byte by byte for: a vector register's spill.
    private static final int MAXIMUM_SLOT_BYTES = 64;

    private static final int[] NONE = new int[0];
    private static final long[] NO_BYTES = new long[0];

    private final FrameModel frames;
    private final int dependentSteps;
    private final double minimumShare;

    public StackSpillRule(FrameModel frames) {
        this(frames, DEFAULT_DEPENDENT_STEPS, DEFAULT_MINIMUM_SHARE);
    }

    public StackSpillRule(FrameModel frames, int dependentSteps, double minimumShare) {
        if (dependentSteps < 0 || minimumShare < 0) {
            throw new IllegalArgumentException("dependentSteps and minimumShare must not be negative");
        }
        this.frames = frames;
        this.dependentSteps = dependentSteps;
        this.minimumShare = minimumShare;
    }

    /** The spills in {@code instructions}, which must be in address order, most samples first. */
    public List<StackSpill> apply(List<Instruction> instructions, RegisterModel registers,
            ToLongFunction<Instruction> sampleCount) {
        return apply(MethodGraphs.of(instructions, registers), sampleCount);
    }

    /** As {@link #apply(List, RegisterModel, ToLongFunction)}, on graphs shared with other rules. */
    public List<StackSpill> apply(MethodGraphs graphs, ToLongFunction<Instruction> sampleCount) {
        ControlFlowGraph controlFlow = graphs.controlFlow();
        List<Instruction> code = controlFlow.instructions();
        int size = code.size();
        long[] samples = new long[size];
        long total = 0;
        for (int i = 0; i < size; i++) {
            samples[i] = sampleCount.applyAsLong(code.get(i));
            total += samples[i];
        }
        Slots slots = Slots.of(controlFlow, CachingRegisterModel.forCode(graphs.registers(), controlFlow), frames);
        if (!slots.anyReload) {
            return List.of();
        }
        DependencyGraph graph = graphs.dependencies();
        BitSet taken = graphs.takenPaths(samples);
        if (total > 0 && !mayReach(graphs, graph, slots, taken, samples, minimumShare * total)) {
            return List.of();
        }
        // Which stores reach each reload: through calls, and with calls ending every slot.
        Scratch scratch = graph.scratch();
        ReachingDefinitions anyWay = slots.solve(controlFlow, slots.known, scratch);
        Relation reaching = anyWay.allWithin(taken);
        // Round loops too: C2 rotates loops, so a reload may be in a block entered only round
        // the back-edge that falls into the header, and what reads it is in the next iteration.
        Relation users = graph.takenDependencies(taken, true).inverse(size);

        // Each reload's spills and its window.
        List<int[]> reloadSpills = new ArrayList<>();
        List<BitSet> reloadWindows = new ArrayList<>();
        List<Integer> reloadIndexes = new ArrayList<>();
        // Spills of the same slot reaching one reload are one finding: the value stored on
        // different ways to the reload (union-find, by spill index).
        int[] group = new int[size];
        for (int i = 0; i < size; i++) {
            group[i] = i;
        }
        for (int reload = 0; reload < size; reload++) {
            if (slots.reads[reload].length == 0 || !taken.get(controlFlow.blockOf(reload))) {
                continue;
            }
            BitSet spills = writers(anyWay, reaching, reload);
            spills.and(slots.spills);
            if (spills.isEmpty()) {
                continue;
            }
            int[] reloadsSpills = spills.stream().toArray();
            for (int a = 0; a < reloadsSpills.length; a++) {
                for (int b = a + 1; b < reloadsSpills.length; b++) {
                    if (slots.slot[reloadsSpills[a]].equals(slots.slot[reloadsSpills[b]])) {
                        union(group, reloadsSpills[a], reloadsSpills[b]);
                    }
                }
            }
            reloadIndexes.add(reload);
            reloadSpills.add(reloadsSpills);
            reloadWindows.add(dependents(controlFlow, graphs.registers(), users, reload));
        }
        // Each group's spills, reloads (by position in reloadIndexes) and window, groups in
        // the order their first spill is met.
        Map<Integer, BitSet> groupSpills = new java.util.TreeMap<>();
        Map<Integer, List<Integer>> groupReloads = new LinkedHashMap<>();
        Map<Integer, BitSet> groupWindows = new LinkedHashMap<>();
        for (int r = 0; r < reloadIndexes.size(); r++) {
            for (int spill : reloadSpills.get(r)) {
                int root = find(group, spill);
                groupSpills.computeIfAbsent(root, g -> new BitSet()).set(spill);
                List<Integer> reloads = groupReloads.computeIfAbsent(root, g -> new ArrayList<>());
                if (reloads.isEmpty() || reloads.get(reloads.size() - 1) != r) {
                    reloads.add(r);
                    groupWindows.computeIfAbsent(root, g -> new BitSet()).or(reloadWindows.get(r));
                }
            }
        }
        // Which stores reach each reload with calls ending every slot, solved only if some
        // group is reported: it gives only the reason.
        ReachingDefinitions withoutCalls = null;
        Relation reachingWithoutCalls = null;
        List<StackSpill> found = new ArrayList<>();
        for (Map.Entry<Integer, List<Integer>> entry : groupReloads.entrySet()) {
            BitSet window = groupWindows.get(entry.getKey());
            long spillSamples = window.stream().mapToLong(i -> samples[i]).sum();
            if (total > 0 && (spillSamples == 0 || spillSamples < minimumShare * total)) {
                continue;
            }
            if (withoutCalls == null) {
                boolean[] noCalls = slots.known.clone();
                for (int i = 0; i < size; i++) {
                    noCalls[i] &= !isCall(code.get(i));
                }
                withoutCalls = slots.solve(controlFlow, noCalls, scratch);
                reachingWithoutCalls = withoutCalls.allWithin(taken);
            }
            BitSet groupsSpills = groupSpills.get(entry.getKey());
            List<StackSpill.Reload> reloads = new ArrayList<>();
            for (int r : entry.getValue()) {
                int reload = reloadIndexes.get(r);
                BitSet direct = writers(withoutCalls, reachingWithoutCalls, reload);
                direct.and(groupsSpills);
                BitSet reloadWindow = reloadWindows.get(r);
                List<Instruction> dependents = new ArrayList<>();
                long windowSamples = 0;
                for (int i = reloadWindow.nextSetBit(0); i >= 0; i = reloadWindow.nextSetBit(i + 1)) {
                    windowSamples += samples[i];
                    if (i != reload) {
                        dependents.add(code.get(i));
                    }
                }
                reloads.add(new StackSpill.Reload(code.get(reload),
                        direct.isEmpty() ? StackSpill.Reason.CALL : StackSpill.Reason.REGISTER_PRESSURE, dependents,
                        windowSamples));
            }
            reloads.sort(Comparator.comparingLong(StackSpill.Reload::samples).reversed()
                    .thenComparingLong(r -> r.reload().address()));
            boolean pressure = reloads.stream().anyMatch(r -> r.reason() == StackSpill.Reason.REGISTER_PRESSURE);
            StackSpill.Reason reason = pressure ? StackSpill.Reason.REGISTER_PRESSURE : StackSpill.Reason.CALL;
            int[] spills = groupSpills.get(entry.getKey()).stream().toArray();
            Optional<Instruction> call = Optional.empty();
            for (int k = 0; !pressure && call.isEmpty() && k < spills.length; k++) {
                call = firstCall(controlFlow, slots, taken, spills[k]).map(code::get);
            }
            List<String> registers = new ArrayList<>();
            for (int spill : spills) {
                for (String register : slots.stored[spill]) {
                    if (!registers.contains(register)) {
                        registers.add(register);
                    }
                }
            }
            found.add(new StackSpill(java.util.Arrays.stream(spills).mapToObj(code::get).toList(), registers,
                    slots.slot[spills[0]], reason, call, reloads, spillSamples, dependentSteps));
        }
        found.sort(Comparator.comparingLong(StackSpill::samples).reversed()
                .thenComparingLong(s -> s.spills().get(0).address()));
        return found;
    }

    /**
     * Whether a finding could have {@code minimum} samples: a bound, without pairing spills
     * and reloads. A finding's samples are its reloads' windows' union, so no finding has
     * more than the union of the windows of every reload on the taken paths that reads a
     * slot some spill writes. Windows are taken here along the method graph's dependencies,
     * within an iteration and carried, every path: restricting paths to those taken only
     * removes definitions, so each such window holds the rule's own.
     */
    private boolean mayReach(MethodGraphs graphs, DependencyGraph graph, Slots slots, BitSet taken, long[] samples,
            double minimum) {
        ControlFlowGraph controlFlow = graphs.controlFlow();
        boolean[] spilled = new boolean[slots.names];
        for (int spill = slots.spills.nextSetBit(0); spill >= 0; spill = slots.spills.nextSetBit(spill + 1)) {
            for (int name : slots.writes[spill]) {
                spilled[name] = true;
            }
        }
        int size = samples.length;
        Relation users = null;
        Relation carriedUsers = null;
        BitSet bound = new BitSet();
        for (int reload = 0; reload < size; reload++) {
            if (!taken.get(controlFlow.blockOf(reload)) || !readsAny(slots.reads[reload], spilled)) {
                continue;
            }
            if (users == null) {
                users = graph.users();
                carriedUsers = graph.carriedWriters().inverse(size);
            }
            bound.or(dependents(controlFlow, graphs.registers(), users, carriedUsers, reload));
        }
        long boundSamples = 0;
        for (int i = bound.nextSetBit(0); i >= 0; i = bound.nextSetBit(i + 1)) {
            boundSamples += samples[i];
        }
        return boundSamples > 0 && boundSamples >= minimum;
    }

    private static boolean readsAny(int[] names, boolean[] spilled) {
        for (int name : names) {
            if (name >= 0 && spilled[name]) {
                return true;
            }
        }
        return false;
    }

    private static int find(int[] group, int i) {
        while (group[i] != i) {
            group[i] = group[group[i]];
            i = group[i];
        }
        return i;
    }

    private static void union(int[] group, int a, int b) {
        int x = find(group, a);
        int y = find(group, b);
        if (x != y) {
            group[Math.max(x, y)] = Math.min(x, y);
        }
    }

    // The writers `solved` gives any of `i`'s reads.
    private static BitSet writers(ReachingDefinitions definitions, Relation solved, int i) {
        BitSet writers = new BitSet();
        for (int r = 0, n = definitions.readCount(i); r < n; r++) {
            int q = definitions.slot(i, r);
            for (int k = solved.start(q), e = solved.end(q); k < e; k++) {
                writers.set(solved.value(k));
            }
        }
        return writers;
    }

    // The reload and the instructions depending on it, up to dependentSteps dependencies on,
    // in the reload's own innermost loop (or outside loops, if it is): a loop the value goes
    // on into has samples of its own work. A dependent that loads (an address computed from
    // the value, x86 arithmetic with a load folded in) is neither counted nor followed: a
    // sample lands on the instruction stalled, so its samples, and what waits for it, are its
    // own load's.
    private BitSet dependents(ControlFlowGraph controlFlow, RegisterModel registers, Relation users, int reload) {
        return dependents(controlFlow, registers, users, null, reload);
    }

    // As above, following the users in either relation (moreUsers may be null).
    private BitSet dependents(ControlFlowGraph controlFlow, RegisterModel registers, Relation users,
            Relation moreUsers, int reload) {
        CachingRegisterModel caching = CachingRegisterModel.forCode(registers, controlFlow);
        int loop = controlFlow.innermostLoop(controlFlow.blockOf(reload));
        BitSet window = new BitSet();
        window.set(reload);
        int[] frontier = {reload};
        for (int step = 0; step < dependentSteps && frontier.length > 0; step++) {
            int[] next = new int[0];
            int n = 0;
            for (int i : frontier) {
                for (int u = 0; u < 2; u++) {
                    Relation of = u == 0 ? users : moreUsers;
                    if (of == null) {
                        continue;
                    }
                    for (int k = of.start(i), e = of.end(i); k < e; k++) {
                        int user = of.value(k);
                        if (!window.get(user) && controlFlow.innermostLoop(controlFlow.blockOf(user)) == loop
                                && !loads(caching, user)) {
                            window.set(user);
                            if (n == next.length) {
                                next = java.util.Arrays.copyOf(next, Math.max(4, 2 * n));
                            }
                            next[n++] = user;
                        }
                    }
                }
            }
            frontier = java.util.Arrays.copyOf(next, n);
        }
        return window;
    }

    // The first call reached from the spill along the taken paths before its slot is stored
    // to again, breadth first.
    private static Optional<Integer> firstCall(ControlFlowGraph controlFlow, Slots slots, BitSet taken, int spill) {
        List<Instruction> code = controlFlow.instructions();
        List<ControlFlowGraph.BasicBlock> blocks = controlFlow.blocks();
        BitSet visited = new BitSet();
        int[] work = new int[blocks.size()];
        int head = 0;
        int tail = 0;
        ControlFlowGraph.BasicBlock block = blocks.get(controlFlow.blockOf(spill));
        int scan = spill + 1;
        while (true) {
            boolean ended = false;
            for (int i = scan; i < block.end(); i++) {
                if (isCall(code.get(i))) {
                    return Optional.of(i);
                }
                if (!slots.known[i] || overlaps(slots.writes[i], slots.writes[spill])) {
                    ended = true;
                    break;
                }
            }
            if (!ended) {
                for (int next : block.successors()) {
                    if (taken.get(next) && !visited.get(next)) {
                        visited.set(next);
                        work[tail++] = next;
                    }
                }
            }
            if (head == tail) {
                return Optional.empty();
            }
            block = blocks.get(work[head++]);
            scan = block.start();
        }
    }

    private static boolean loads(CachingRegisterModel registers, int i) {
        for (MemoryAccess access : registers.memoryAccesses(i)) {
            if (access.loads()) {
                return true;
            }
        }
        return false;
    }

    private static boolean overlaps(int[] a, int[] b) {
        for (int x : a) {
            for (int y : b) {
                if (x == y) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isCall(Instruction instruction) {
        InstructionKind kind = instruction.kind();
        return kind == InstructionKind.CALL || kind == InstructionKind.INDIRECT_CALL;
    }

    /*
     * The stack slots each instruction reads and writes, as names of the bytes at their offset
     * from the stack pointer ("sp+0x40"), the method over, and which stores are spills (store
     * a register). Unknown instructions, moves of the stack pointer other than a push or pop,
     * and stores to the stack at offsets that can't be told end every slot (not known).
     */
    private static final class Slots {
        // Each instruction's slot names read and written: its bytes, numbered densely over the
        // names known instructions write (a name nothing writes is read as -1).
        final int[][] reads;
        final int[][] writes;
        int names;
        // While building: the bytes, by offset.
        private final long[][] readBytes;
        private final long[][] writeBytes;
        final boolean[] known;
        final BitSet spills = new BitSet();
        final List<String>[] stored;
        final FrameModel.StackSlot[] slot;
        boolean anyReload;

        @SuppressWarnings("unchecked")
        private Slots(int size) {
            reads = new int[size][];
            writes = new int[size][];
            readBytes = new long[size][];
            writeBytes = new long[size][];
            known = new boolean[size];
            stored = new List[size];
            slot = new FrameModel.StackSlot[size];
        }

        static Slots of(ControlFlowGraph controlFlow, CachingRegisterModel registers, FrameModel frames) {
            List<Instruction> code = controlFlow.instructions();
            Slots slots = new Slots(code.size());
            String sp = frames.stackPointer();
            Optional<String> link = frames.linkRegister();
            // Pushes not yet popped in the block: the offsets between aren't the frame's.
            int pushed = 0;
            for (int i = 0; i < code.size(); i++) {
                slots.readBytes[i] = NO_BYTES;
                slots.writeBytes[i] = NO_BYTES;
                Instruction instruction = code.get(i);
                RegisterUsage usage = registers.usage(i);
                slots.known[i] = usage.known();
                if (controlFlow.blocks().get(controlFlow.blockOf(i)).start() == i) {
                    pushed = 0;
                }
                boolean store = instruction.kind() == InstructionKind.STORE || !usage.stored().isEmpty();
                if (!isCall(instruction) && usage.writes().contains(sp)) {
                    if (store && registers.addresses(i).contains(sp)) {
                        pushed++;
                    } else if (instruction.kind() == InstructionKind.LOAD && registers.addresses(i).contains(sp)) {
                        pushed = Math.max(0, pushed - 1);
                    } else {
                        // The frame moves (sub sp, sp, #0x30): no slot is what it was.
                        pushed = 0;
                        slots.known[i] = false;
                    }
                    continue;
                }
                if (pushed > 0 || !registers.addresses(i).contains(sp)) {
                    continue;
                }
                // The frame record: the caller's frame pointer and the return address.
                if (link.isPresent() && (usage.reads().contains(link.get()) || usage.writes().contains(link.get()))) {
                    continue;
                }
                Optional<FrameModel.StackSlot> at = frames.stackSlot(instruction);
                boolean loads = false;
                boolean stores = false;
                for (MemoryAccess access : registers.memoryAccesses(i)) {
                    if (access.address().base() != null && access.address().base().equals(sp)) {
                        loads |= access.loads();
                        stores |= access.stores();
                    }
                }
                if (at.isEmpty() || at.get().length() > MAXIMUM_SLOT_BYTES) {
                    // Somewhere in the frame: a store may overwrite any slot.
                    if (stores) {
                        slots.known[i] = false;
                    }
                    continue;
                }
                long[] names = bytes(at.get());
                if (loads) {
                    slots.readBytes[i] = names;
                    slots.anyReload = true;
                }
                if (stores) {
                    slots.writeBytes[i] = names;
                    if (!usage.stored().isEmpty()) {
                        slots.spills.set(i);
                        slots.stored[i] = List.copyOf(usage.stored());
                        slots.slot[i] = at.get();
                    }
                }
            }
            slots.number();
            return slots;
        }

        // Numbers the bytes known instructions write, by offset, and the names read by them.
        private void number() {
            int count = 0;
            for (int i = 0; i < writeBytes.length; i++) {
                if (known[i]) {
                    count += writeBytes[i].length;
                }
            }
            long[] written = new long[count];
            int n = 0;
            for (int i = 0; i < writeBytes.length; i++) {
                if (known[i]) {
                    for (long b : writeBytes[i]) {
                        written[n++] = b;
                    }
                }
            }
            java.util.Arrays.sort(written);
            int distinct = 0;
            for (int k = 0; k < n; k++) {
                if (k == 0 || written[k] != written[k - 1]) {
                    written[distinct++] = written[k];
                }
            }
            names = distinct;
            for (int i = 0; i < reads.length; i++) {
                writes[i] = known[i] ? ids(writeBytes[i], written, distinct) : NONE;
                reads[i] = ids(readBytes[i], written, distinct);
            }
        }

        private static int[] ids(long[] bytes, long[] names, int count) {
            if (bytes.length == 0) {
                return NONE;
            }
            int[] ids = new int[bytes.length];
            for (int k = 0; k < bytes.length; k++) {
                int at = java.util.Arrays.binarySearch(names, 0, count, bytes[k]);
                ids[k] = at < 0 ? -1 : at;
            }
            return ids;
        }

        // Reaching definitions of the slots' names, with `known` instructions' writes.
        ReachingDefinitions solve(ControlFlowGraph controlFlow, boolean[] known, Scratch scratch) {
            return new ReachingDefinitions(controlFlow, known, reads.clone(), writes.clone(), names, scratch, name -> -1);
        }

        private static long[] bytes(FrameModel.StackSlot slot) {
            long[] bytes = new long[slot.length()];
            for (int b = 0; b < bytes.length; b++) {
                bytes[b] = slot.offset() + b;
            }
            return bytes;
        }
    }
}
