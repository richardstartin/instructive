package instructive.analyse;

import instructive.disassemble.Address;
import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import instructive.disassemble.MemoryAccess;
import instructive.disassemble.RegisterModel;
import instructive.disassemble.RegisterUsage;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * A register model that remembers what it said about each instruction of one method's code,
 * so a method's graphs and rules parse each instruction's operands once between them. Kept in
 * arrays by instruction index. Code holding an index asks by index ({@link #usage(int)} and
 * the like): through {@link RegisterModel}'s methods an instruction is found by its address,
 * a binary search (the code is in address order, each address once), and must be the code's
 * own instruction there; any other is passed to the model uncached. Asked by instruction,
 * the graphs, {@link MemoryLocations}, {@link Spills} and {@link IssueSchedule} made 4.25 M
 * searches for a recording's 820 k instructions, about 11% of the native analysis. Meant to
 * live as long as one method's {@link MethodGraphs}; not thread-safe.
 *
 * <p>Knowing the code, it also says what a call writes that its encoding doesn't: the
 * register it returns its result in, if it returns one ({@link CallEffects#result}).
 */
final class CachingRegisterModel implements RegisterModel {

    private final RegisterModel model;
    private final ControlFlowGraph controlFlow;
    private final List<Instruction> code;
    private final RegisterUsage[] usage;
    private final Set<String>[] addresses;
    private final List<MemoryAccess>[] memoryAccesses;
    private final Optional<Map.Entry<String, Address>>[] computedAddress;
    // With an encoding cache below: each instruction's entry, looked up once for every kind of
    // answer (a lookup there hashes the encoding); NO_ENTRY if it has none.
    private final EncodingCachingRegisterModel texts;
    private final EncodingCachingRegisterModel.Entry[] entries;
    private static final EncodingCachingRegisterModel.Entry NO_ENTRY = new EncodingCachingRegisterModel.Entry(0, 0, 0);
    // Each instruction's registers by number: the encoding cache's numbers if there is one
    // (shared by every method it serves), else this method's own.
    private final RegisterNumbers numbers;
    private final String stackPointer;
    private final RegisterNumbers.Numbered[] numbered;

    @SuppressWarnings("unchecked")
    private CachingRegisterModel(RegisterModel model, ControlFlowGraph controlFlow) {
        this.model = model;
        this.controlFlow = controlFlow;
        this.code = controlFlow.instructions();
        int size = code.size();
        this.usage = new RegisterUsage[size];
        this.addresses = new Set[size];
        this.memoryAccesses = new List[size];
        this.computedAddress = new Optional[size];
        this.texts = model instanceof EncodingCachingRegisterModel ? (EncodingCachingRegisterModel) model : null;
        this.entries = texts == null ? null : new EncodingCachingRegisterModel.Entry[size];
        this.numbers = texts == null ? new RegisterNumbers() : texts.numbers();
        this.stackPointer = model.stackPointer().orElse(null);
        this.numbered = new RegisterNumbers.Numbered[size];
    }

    /**
     * Instruction {@code index}'s {@linkplain IssueSchedule#laneClass lane class}, by
     * encoding if the model below remembers encodings.
     */
    int laneClass(int index) {
        Instruction instruction = code.get(index);
        EncodingCachingRegisterModel.Entry entry = entry(index, instruction);
        return entry == null ? IssueSchedule.laneClass(instruction) : entry.laneClass(instruction);
    }

    /** The register numbers {@link #numbered} uses. */
    RegisterNumbers numbers() {
        return numbers;
    }

    /** Instruction {@code index}'s registers by number. */
    RegisterNumbers.Numbered numbered(int index) {
        RegisterNumbers.Numbered known = numbered[index];
        if (known == null) {
            Instruction instruction = code.get(index);
            EncodingCachingRegisterModel.Entry entry = entry(index, instruction);
            // A call's usage depends on the code around it (CallEffects), not on its encoding.
            known = numbered[index] = entry == null || isCall(instruction)
                    ? numbers.numbered(usage(index), stackPointer)
                    : entry.numbered(texts, instruction);
        }
        return known;
    }

    /** {@code registers} as a caching model of {@code controlFlow}'s code: itself if it is one. */
    static CachingRegisterModel forCode(RegisterModel registers, ControlFlowGraph controlFlow) {
        if (registers instanceof CachingRegisterModel caching && caching.controlFlow == controlFlow) {
            return caching;
        }
        return new CachingRegisterModel(registers instanceof CachingRegisterModel caching ? caching.model : registers,
                controlFlow);
    }

    private static boolean isCall(Instruction instruction) {
        return instruction.kind() == InstructionKind.CALL || instruction.kind() == InstructionKind.INDIRECT_CALL;
    }

    // A call's usage, writing the register it returns its result in, if it returns one.
    private static RegisterUsage withResult(RegisterUsage usage, Optional<String> result) {
        if (result.isEmpty() || usage.writes().contains(result.get())) {
            return usage;
        }
        Set<String> writes = new LinkedHashSet<>(usage.writes());
        writes.add(result.get());
        return new RegisterUsage(usage.reads(), writes, usage.stored(), usage.known());
    }

    // Instruction i's entry in the encoding cache, or null if it has none (or there's no such cache).
    private EncodingCachingRegisterModel.Entry entry(int i, Instruction instruction) {
        if (entries == null) {
            return null;
        }
        EncodingCachingRegisterModel.Entry entry = entries[i];
        if (entry == null) {
            entry = texts.entry(instruction);
            entries[i] = entry == null ? NO_ENTRY : entry;
        }
        return entry == NO_ENTRY ? null : entry;
    }

    /** {@code model} with a cache of its own for {@code controlFlow}'s code, or null for null. */
    static RegisterModel of(RegisterModel model, ControlFlowGraph controlFlow) {
        if (model == null || model instanceof CachingRegisterModel) {
            return model;
        }
        return new CachingRegisterModel(model, controlFlow);
    }

    // The instruction's index in the code, or -1 if it isn't the code's own.
    private int indexOf(Instruction instruction) {
        int index = controlFlow.indexOfAddress(instruction.address());
        return index >= 0 && code.get(index) == instruction ? index : -1;
    }

    @Override
    public RegisterUsage usage(Instruction instruction) {
        int i = indexOf(instruction);
        return i < 0 ? model.usage(instruction) : usage(i);
    }

    /** {@link #usage(Instruction)} of the code's instruction {@code index}. */
    RegisterUsage usage(int index) {
        RegisterUsage known = usage[index];
        if (known == null) {
            Instruction instruction = code.get(index);
            EncodingCachingRegisterModel.Entry entry = entry(index, instruction);
            known = entry == null ? model.usage(instruction) : entry.usage(texts.model(), instruction);
            if (isCall(instruction)) {
                known = withResult(known, CallEffects.result(code, index));
            }
            usage[index] = known;
        }
        return known;
    }

    @Override
    public Set<String> addresses(Instruction instruction) {
        int i = indexOf(instruction);
        return i < 0 ? model.addresses(instruction) : addresses(i);
    }

    /** {@link #addresses(Instruction)} of the code's instruction {@code index}. */
    Set<String> addresses(int index) {
        Set<String> known = addresses[index];
        if (known == null) {
            Instruction instruction = code.get(index);
            EncodingCachingRegisterModel.Entry entry = entry(index, instruction);
            known = addresses[index] = entry == null ? model.addresses(instruction) : entry.addresses(texts.model(), instruction);
        }
        return known;
    }

    @Override
    public List<MemoryAccess> memoryAccesses(Instruction instruction) {
        int i = indexOf(instruction);
        return i < 0 ? model.memoryAccesses(instruction) : memoryAccesses(i);
    }

    /** {@link #memoryAccesses(Instruction)} of the code's instruction {@code index}. */
    List<MemoryAccess> memoryAccesses(int index) {
        List<MemoryAccess> known = memoryAccesses[index];
        if (known == null) {
            Instruction instruction = code.get(index);
            EncodingCachingRegisterModel.Entry entry = entry(index, instruction);
            known = memoryAccesses[index] = entry == null ? model.memoryAccesses(instruction)
                    : entry.memoryAccesses(texts.model(), instruction);
        }
        return known;
    }

    @Override
    public Optional<Map.Entry<String, Address>> computedAddress(Instruction instruction) {
        int i = indexOf(instruction);
        return i < 0 ? model.computedAddress(instruction) : computedAddress(i);
    }

    /** {@link #computedAddress(Instruction)} of the code's instruction {@code index}. */
    Optional<Map.Entry<String, Address>> computedAddress(int index) {
        Optional<Map.Entry<String, Address>> known = computedAddress[index];
        if (known == null) {
            Instruction instruction = code.get(index);
            EncodingCachingRegisterModel.Entry entry = entry(index, instruction);
            known = computedAddress[index] = entry == null ? model.computedAddress(instruction)
                    : entry.computedAddress(texts.model(), instruction);
        }
        return known;
    }

    @Override
    public Optional<String> stackPointer() {
        return model.stackPointer();
    }
}
