package instructive.analyse;

import instructive.analyse.aarch64.Aarch64CheckModel;
import instructive.analyse.x86.X86CheckModel;
import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import instructive.disassemble.Operand.Register;
import java.util.List;
import java.util.Optional;

/**
 * What a call in compiled code does that the call instruction alone doesn't say, from the
 * code around it: whether it returns, and the register it returns its result in.
 *
 * <p><b>Uncommon traps never return.</b> C2 calls the uncommon trap blob with the trap
 * request, a negative number, in {@code w1} (AArch64) or {@code esi} (x86-64), moved there
 * in the call's block; the blob deoptimises the frame and continues in the interpreter. The
 * code after the call belongs to other paths, so {@link ControlFlowGraph} ends the trap's
 * path there. Letting it fall through joined unrelated paths into cycles: in javac's
 * {@code Symtab.enterClass} one strongly connected component held 3262 of its
 * instructions, which the rules falling back to cycles took for a loop, and loops C2 enters
 * in the middle weren't natural. Every one of 47,071 calls of that shape in two javac
 * recordings called the same address, the blob.
 *
 * <p><b>A call that returns writes its result register</b> ({@code x0}, {@code rax}): the
 * register models only say a call writes the link register or the stack, so a value passed
 * in the result register appeared to come back out of the call unchanged, and dependency
 * chains ran from a call's argument through it to its result (in javac, 40% of straight-line
 * chains, and every loop-carried chain carried through a call). A call returns a result
 * when it is a call node C2 compiled: a Java call (followed by the post-call {@code nop}
 * of JDK 21+, or an inline cache call), or a call into the VM's C++ code (to an absolute
 * address moved into the register it calls) with an argument set up in the first argument
 * register ({@code x0}, {@code rdi}). Calls into stubs that take their arguments in other
 * registers and keep the rest ({@code zero_blocks}, the nmethod entry barrier, a slow path
 * saving registers around it) are left as they are: their callers rely on registers
 * surviving them. Only the result register: the other registers calls may change aren't
 * read after them in C2's code, so clobbering them broke no more chains (3 more of 5563 in
 * javac) and would cut the dependencies of stubs that keep registers.
 */
final class CallEffects {

    // How far back in its block a call's set-up is looked for.
    private static final int LOOKBACK = 12;
    private static final Aarch64CheckModel AARCH64_CHECKS = new Aarch64CheckModel();
    private static final X86CheckModel X86_CHECKS = new X86CheckModel();

    private CallEffects() {}

    private static boolean isCall(Instruction instruction) {
        return instruction.kind() == InstructionKind.CALL || instruction.kind() == InstructionKind.INDIRECT_CALL;
    }

    private static boolean isX86(Instruction call) {
        return call.mnemonic().equals("call");
    }

    /** Whether instruction {@code index} is a call to an uncommon trap, which never returns. */
    static boolean isUncommonTrap(List<Instruction> code, int index) {
        Instruction call = code.get(index);
        if (!isCall(call)) {
            return false;
        }
        for (int i = index - 1; i >= Math.max(0, index - LOOKBACK); i--) {
            Instruction instruction = code.get(i);
            if (instruction.kind().isControlFlow()) {
                return false;
            }
            if ((isX86(call) ? X86_CHECKS.trapRequest(instruction) : AARCH64_CHECKS.trapRequest(instruction))
                    .isPresent()) {
                return true;
            }
        }
        return false;
    }

    /** The canonical register call {@code index} returns its result in, if it returns one. */
    static Optional<String> result(List<Instruction> code, int index) {
        Instruction call = code.get(index);
        if (!isCall(call) || isUncommonTrap(code, index)) {
            return Optional.empty();
        }
        boolean x86 = isX86(call);
        boolean inlineCache = false;
        boolean absolute = false;
        boolean argument = false;
        for (int i = index - 1; i >= Math.max(0, index - LOOKBACK); i--) {
            Instruction instruction = code.get(i);
            if (instruction.kind().isControlFlow()) {
                break;
            }
            String mnemonic = instruction.mnemonic();
            if (index - i <= 4) {
                inlineCache |= x86 ? mnemonic.equals("movabs") && writes(instruction, "rax")
                        : (mnemonic.equals("mov") || mnemonic.equals("movk")) && writes(instruction, "x9");
            }
            if (call.kind() == InstructionKind.INDIRECT_CALL && call.hasOperandList() && call.operandCount() == 1
                    && call.operand(0) instanceof Register target && writes(instruction, target.canonical())
                    && (mnemonic.equals("mov") || mnemonic.equals("movk") || mnemonic.equals("movabs"))) {
                absolute = true;
            }
            argument |= writes(instruction, x86 ? "rdi" : "x0");
        }
        boolean returns = postCallNop(code, index, x86) || inlineCache || absolute && argument;
        return returns ? Optional.of(x86 ? "rax" : "x0") : Optional.empty();
    }

    // JDK 21+ marks the return address of a Java call with a nop: AArch64 "nop" then
    // "movk xzr, #..."; x86-64 "nop dword ptr [rax + rax + ...]".
    private static boolean postCallNop(List<Instruction> code, int index, boolean x86) {
        if (x86) {
            return index + 1 < code.size() && code.get(index + 1).mnemonic().equals("nop")
                    && code.get(index + 1).operands().startsWith("dword ptr [rax + rax");
        }
        return index + 2 < code.size() && code.get(index + 1).mnemonic().equals("nop")
                && code.get(index + 2).mnemonic().equals("movk") && code.get(index + 2).hasOperandList()
                && code.get(index + 2).operandCount() > 0 && code.get(index + 2).operand(0) instanceof Register zero
                && zero.name().equals("xzr");
    }

    private static boolean writes(Instruction instruction, String register) {
        return instruction.hasOperandList() && instruction.operandCount() > 0
                && instruction.operand(0) instanceof Register written && register.equals(written.canonical());
    }
}
