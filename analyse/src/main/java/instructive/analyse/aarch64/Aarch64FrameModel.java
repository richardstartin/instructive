package instructive.analyse.aarch64;

import static instructive.disassemble.aarch64.Aarch64Operands.firstChar;
import static instructive.disassemble.aarch64.Aarch64Operands.is;
import static instructive.disassemble.aarch64.Aarch64Operands.isX;
import static instructive.disassemble.aarch64.Aarch64Operands.memoryIndex;
import static instructive.disassemble.aarch64.Aarch64Operands.value;

import instructive.analyse.FrameModel;
import instructive.disassemble.Instruction;
import instructive.disassemble.Operand;
import instructive.disassemble.Operand.Immediate;
import instructive.disassemble.Operand.Memory;
import instructive.disassemble.Operand.Register;
import instructive.disassemble.Operand.RegisterList;
import java.util.Optional;
import java.util.Set;

/** {@link FrameModel} for AArch64: HotSpot keeps the current thread in {@code x28}. */
public final class Aarch64FrameModel implements FrameModel {
    @Override
    public String stackPointer() {
        return "sp";
    }

    @Override
    public Optional<String> linkRegister() {
        return Optional.of("x30");
    }

    @Override
    public String threadRegister() {
        return "x28";
    }

    @Override
    public Set<String> callRegisters() {
        return Set.of("x0", "x1", "x2", "x3", "x4", "x5", "x6", "x7", "x8", "x9");
    }

    @Override
    public boolean isSafepointPoll(Instruction instruction) {
        // "ldr wzr, [x8]"
        return instruction.mnemonic().equals("ldr") && instruction.hasOperandList() && instruction.operandCount() >= 2
                && is(instruction.operand(0), "wzr") && instruction.operand(1) instanceof Memory memory
                && memory.base().name().startsWith("x");
    }

    // The registers before the memory operand, then an immediate offset from sp in hex;
    // pre-indexed with "!", post-indexed with a hex immediate after it (both at the old sp's
    // offset or the new one's, whichever the access uses).
    @Override
    public Optional<StackSlot> stackSlot(Instruction instruction) {
        if (!instruction.hasOperandList()) {
            return Optional.empty();
        }
        int memory = memoryIndex(instruction);
        int count = instruction.operandCount();
        if (memory < 0 || !(instruction.operand(memory) instanceof Memory slot) || !is(slot.base(), "sp")
                || slot.extend() != null || slot.offset() != null && !isHex(slot.offset())
                || count > memory + 2 || count == memory + 2 && !isHex(instruction.operand(memory + 1))) {
            return Optional.empty();
        }
        // The registers transferred, as the text lists them: each of a list's.
        int registers = 0;
        for (int i = 0; i < memory; i++) {
            Operand operand = instruction.operand(i);
            if (operand instanceof RegisterList list) {
                if (list.lane() >= 0) {
                    return Optional.empty();
                }
                registers += list.registers().length;
            } else if (operand instanceof Register register && register.lane() >= 0) {
                return Optional.empty();
            } else {
                registers++;
            }
        }
        int width = memory == 0 ? 0 : switch (firstChar(instruction)) {
            case 'b' -> 1;
            case 'h' -> 2;
            case 'w', 's' -> 4;
            case 'x', 'd' -> 8;
            case 'q' -> 16;
            default -> 0;
        };
        String mnemonic = instruction.mnemonic();
        if (mnemonic.endsWith("b") && !mnemonic.startsWith("ldp") && !mnemonic.startsWith("stp")) {
            width = 1;
        } else if (mnemonic.endsWith("h")) {
            width = 2;
        } else if (mnemonic.equals("ldrsw") || mnemonic.equals("ldursw")) {
            width = 4;
        }
        if (width == 0 || registers == 0) {
            return Optional.empty();
        }
        long offset = slot.offset() == null ? 0 : value(slot.offset());
        return Optional.of(new StackSlot(offset, width * registers));
    }

    private static boolean isHex(Operand operand) {
        return operand instanceof Immediate immediate && immediate.isHex();
    }

    @Override
    public boolean loadsPollingWord(Instruction instruction) {
        // "ldr x8, [x28, #0x30]"
        return instruction.mnemonic().equals("ldr") && instruction.hasOperandList() && instruction.operandCount() == 2
                && isX(instruction.operand(0)) && instruction.operand(1) instanceof Memory memory
                && is(memory.base(), "x28") && memory.offset() instanceof Immediate offset && offset.isHex()
                && offset.isUnsignedInteger() && memory.extend() == null && !memory.preIndexed();
    }
}
