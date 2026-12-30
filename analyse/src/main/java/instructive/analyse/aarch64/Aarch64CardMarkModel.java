package instructive.analyse.aarch64;

import static instructive.disassemble.aarch64.Aarch64Operands.is;
import static instructive.disassemble.aarch64.Aarch64Operands.isGeneral;
import static instructive.disassemble.aarch64.Aarch64Operands.isUnsignedInteger;
import static instructive.disassemble.aarch64.Aarch64Operands.isX;
import static instructive.disassemble.aarch64.Aarch64Operands.isXOrSp;
import static instructive.disassemble.aarch64.Aarch64Operands.value;

import instructive.analyse.CardMarkModel;
import instructive.disassemble.Instruction;
import instructive.disassemble.Operand;
import instructive.disassemble.Operand.Immediate;
import instructive.disassemble.Operand.Memory;
import instructive.disassemble.Operand.Register;
import instructive.disassemble.Operand.Shift;
import instructive.disassemble.Operand.Word;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * {@link CardMarkModel} for AArch64, over {@link instructive.disassemble.aarch64.Aarch64Disassembler}'s
 * text. C2's card mark is:
 * <pre>
 * str w15, [x14]              // the reference store
 * lsr x11, x14, #9            // the card's index
 * strb wzr, [x6, x11, lsl #0] // dirty it: x6 holds the card table's base
 * </pre>
 * or, with {@code -XX:+UseCondCardMark}:
 * <pre>
 * lsr x13, x14, #9
 * add x13, x7, x13
 * ldrsb w15, [x13]
 * cbz w15, done               // already dirty
 * strb wzr, [x13]
 * </pre>
 */
public final class Aarch64CardMarkModel implements CardMarkModel {

    @Override
    public Optional<Operation> describe(Instruction instruction) {
        String mnemonic = instruction.mnemonic();
        if (!instruction.hasOperandList()) {
            return Optional.empty();
        }
        int count = instruction.operandCount();
        switch (mnemonic) {
            case "lsr" -> {
                // "lsr x10, x11, #9"
                if (count == 3 && isX(instruction.operand(0)) && isX(instruction.operand(1))
                        && instruction.operand(2) instanceof Immediate shift && shift.format() == Immediate.DECIMAL
                        && shift.value() >= 0) {
                    int amount = (int) shift.value();
                    String source = name(instruction.operand(1));
                    if (amount >= 7 && amount <= 10) {
                        return Optional.of(new CardIndex(source, amount));
                    }
                    if (amount >= 20 && amount <= 29) {
                        return Optional.of(new RegionShift(source, amount));
                    }
                }
                return Optional.empty();
            }
            case "strb", "sturb" -> {
                // "strb wzr, [x13, x12]"
                if (count != 2 || !is(instruction.operand(0), "wzr")) {
                    return Optional.empty();
                }
                List<String> address = address(instruction.operand(1));
                return address.isEmpty() ? Optional.empty() : Optional.of(new CardStore(address));
            }
            case "ldrb", "ldrsb", "ldurb", "ldursb" -> {
                List<String> address = count == 2 ? address(instruction.operand(1)) : List.of();
                return address.isEmpty() ? Optional.empty() : Optional.of(new CardCheck(address, OptionalLong.empty()));
            }
            case "eor" -> {
                // "eor x10, x11, x12"
                return count == 3 && isX(instruction.operand(0)) && isX(instruction.operand(1)) && isX(instruction.operand(2))
                        ? Optional.of(new Xor(List.of(name(instruction.operand(1)), name(instruction.operand(2)))))
                        : Optional.empty();
            }
            case "dmb" -> {
                return count == 1 && instruction.operand(0) instanceof Word option
                        && (option.text().equals("ish") || option.text().equals("sy")) ? Optional.of(new Fence()) : Optional.empty();
            }
            case "cmp" -> {
                // "cmp w15, #0x2"
                return count == 2 && isGeneral(instruction.operand(0)) && isUnsignedInteger(instruction.operand(1))
                        ? Optional.of(new Compare(((Register) instruction.operand(0)).canonical(), value(instruction.operand(1))))
                        : Optional.empty();
            }
            case "add" -> {
                // "add x10, x11, x12", "add x10, x11, #0x10"
                if (count != 3 || !isX(instruction.operand(0)) || !isX(instruction.operand(1))) {
                    return Optional.empty();
                }
                Operand third = instruction.operand(2);
                if (isX(third)) {
                    return Optional.of(new Add(new ArrayList<>(List.of(name(instruction.operand(1)), name(third)))));
                }
                return isUnsignedInteger(third) ? Optional.of(new Add(new ArrayList<>(List.of(name(instruction.operand(1))))))
                        : Optional.empty();
            }
            case "mov" -> {
                return count == 2 && isX(instruction.operand(0)) && isX(instruction.operand(1))
                        ? Optional.of(new Move(name(instruction.operand(1))))
                        : Optional.empty();
            }
            default -> {
                return Optional.empty();
            }
        }
    }

    private static String name(Operand register) {
        return ((Register) register).name();
    }

    // The registers of a memory operand addressing a card: "[x6, x11, lsl #0]", "[x13]",
    // "[x13, #0x0]"; none for one based on sp, with a displacement or of another form. A
    // card's address is the table's base plus the card index, nothing more: every card
    // store and check C2 emitted in javac under the Serial and Parallel collectors had none,
    // while "strb wzr, [x20, #0x10]" sets a boolean field.
    private static List<String> address(Operand operand) {
        if (!(operand instanceof Memory memory) || memory.preIndexed() || !isXOrSp(memory.base())
                || is(memory.base(), "sp")) {
            return List.of();
        }
        Operand offset = memory.offset();
        Operand extend = memory.extend();
        if (offset == null) {
            return extend == null ? new ArrayList<>(List.of(memory.base().name())) : List.of();
        }
        if (isX(offset) && (extend == null || isLsl0(extend))) {
            return new ArrayList<>(List.of(memory.base().name(), name(offset)));
        }
        return isUnsignedInteger(offset) && extend == null && value(offset) == 0
                ? new ArrayList<>(List.of(memory.base().name())) : List.of();
    }

    private static boolean isLsl0(Operand operand) {
        return operand instanceof Shift shift && shift.operation().equals("lsl") && shift.amount() != null
                && shift.amount().format() == Immediate.DECIMAL && shift.amount().value() == 0;
    }
}
