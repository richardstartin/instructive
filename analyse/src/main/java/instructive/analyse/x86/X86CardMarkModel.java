package instructive.analyse.x86;

import instructive.analyse.CardMarkModel;
import instructive.disassemble.Instruction;
import instructive.disassemble.Operand.Pointer;
import instructive.disassemble.Operand;
import instructive.disassemble.x86.X86Registers;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * {@link CardMarkModel} for x86-64, over {@link instructive.disassemble.x86.X86Disassembler}'s
 * Intel syntax. C2's card mark is:
 * <pre>
 * lea r8, [rsi + 4*r8 + 0x10]
 * mov dword ptr [r8], r10d          // the reference store
 * shr r8, 0x9                       // the card's index
 * mov byte ptr [r14 + r8], r12b     // dirty it: r14 holds the card table's base
 * </pre>
 * where {@code r12} is the compressed oop base, zero with zero-based compressed oops, and
 * otherwise an immediate 0 is stored. With {@code -XX:+UseCondCardMark}:
 * <pre>
 * shr rsi, 0x9
 * movabs rax, base
 * add rax, rsi
 * cmp byte ptr [rax], 0x0
 * je done                           // already dirty
 * mov byte ptr [rax], r12b
 * </pre>
 */
public final class X86CardMarkModel implements CardMarkModel {

    @Override
    public Optional<Operation> describe(Instruction instruction) {
        String mnemonic = instruction.mnemonic();
        if (!instruction.hasOperandList()) {
            return Optional.empty();
        }
        int count = instruction.operandCount();
        switch (mnemonic) {
            case "shr" -> {
                if (count == 2 && X86Operands.isWide(instruction.operand(0))
                        && X86Operands.isUnsignedImmediate(instruction.operand(1))) {
                    long shift = X86Operands.value(instruction.operand(1));
                    String source = X86Registers.canonical(instruction.operand(0));
                    if (shift >= 7 && shift <= 10) {
                        return Optional.of(new CardIndex(source, (int) shift));
                    }
                    if (shift >= 20 && shift <= 29) {
                        return Optional.of(new RegionShift(source, (int) shift));
                    }
                }
                return Optional.empty();
            }
            case "mov" -> {
                if (count != 2) {
                    return Optional.empty();
                }
                // A zero byte: an immediate, or the zero compressed oop base in r12.
                List<String> address = address(instruction.operand(0));
                Operand value = instruction.operand(1);
                if (!address.isEmpty() && (X86Operands.isUnsignedImmediate(value) && X86Operands.value(value) == 0
                        || X86Operands.is(value, "r12b"))) {
                    return Optional.of(new CardStore(address));
                }
                if (X86Operands.isWide(instruction.operand(0)) && X86Operands.isWide(value)) {
                    return Optional.of(new Move(X86Registers.canonical(value)));
                }
                return Optional.empty();
            }
            case "cmp", "movzx", "movsx" -> {
                // "cmp byte ptr [rax], 0x0", "movzx eax, byte ptr [rax]"
                for (int i = 0; i < count; i++) {
                    List<String> address = address(instruction.operand(i));
                    if (!address.isEmpty()) {
                        OptionalLong value = mnemonic.equals("cmp") && X86Operands.isUnsignedImmediate(instruction.operand(1))
                                ? OptionalLong.of(X86Operands.value(instruction.operand(1))) : OptionalLong.empty();
                        return Optional.of(new CardCheck(address, value));
                    }
                }
                return Optional.empty();
            }
            case "xor" -> {
                // "xor r14, r13", not a zeroing idiom
                if (count == 2 && X86Operands.isWide(instruction.operand(0)) && X86Operands.isWide(instruction.operand(1))
                        && instruction.operand(0) != instruction.operand(1)) {
                    return Optional.of(new Xor(List.of(X86Registers.canonical(instruction.operand(0)),
                            X86Registers.canonical(instruction.operand(1)))));
                }
                return Optional.empty();
            }
            case "mfence" -> {
                return Optional.of(new Fence());
            }
            case "lock add", "lock or" -> {
                // "lock add dword ptr [rsp - 0x40], 0x0": HotSpot's StoreLoad fence
                return X86Operands.isStackFence(instruction) ? Optional.of(new Fence()) : Optional.empty();
            }
            case "add" -> {
                if (count != 2 || !X86Operands.isWide(instruction.operand(0))) {
                    return Optional.empty();
                }
                List<String> sources = new ArrayList<>(List.of(X86Registers.canonical(instruction.operand(0))));
                if (X86Operands.isWide(instruction.operand(1))) {
                    sources.add(X86Registers.canonical(instruction.operand(1)));
                }
                return Optional.of(new Add(sources));
            }
            case "lea" -> {
                if (count != 2 || !X86Operands.isWide(instruction.operand(0))
                        || !(instruction.operand(1) instanceof Pointer pointer)) {
                    return Optional.empty();
                }
                List<String> sources = registers(pointer);
                return sources.isEmpty() ? Optional.empty() : Optional.of(new Add(sources));
            }
            default -> {
                return Optional.empty();
            }
        }
    }

    // The registers addressing a card, "byte ptr [rax + rbx]", or none if the operand isn't a
    // byte addressed by registers alone: a card's address is the table's base plus the card
    // index ("byte ptr [r11 + 0x10]" is a boolean field).
    private static List<String> address(Operand operand) {
        Pointer pointer = X86Operands.plainPointer(operand);
        return pointer != null && pointer.size() == 1 && pointer.displacement() == 0 ? registers(pointer) : List.of();
    }

    // The tracked registers of an address, in order.
    private static List<String> registers(Pointer pointer) {
        List<String> registers = new ArrayList<>(2);
        if (pointer.base() != null && pointer.base().canonical() != null) {
            registers.add(pointer.base().canonical());
        }
        if (pointer.index() != null && pointer.index().canonical() != null) {
            registers.add(pointer.index().canonical());
        }
        return registers;
    }
}
