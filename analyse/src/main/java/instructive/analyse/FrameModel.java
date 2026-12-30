package instructive.analyse;

import instructive.analyse.aarch64.Aarch64FrameModel;
import instructive.analyse.x86.X86FrameModel;
import instructive.disassemble.Instruction;

import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * The instructions of one architecture that touch HotSpot's runtime structures rather than
 * the program's data, as {@link InstructionRoles} needs to know them: the stack pointer
 * that spill slots are addressed from, and the load or test that polls for a safepoint.
 * Registers are named canonically, as the architecture's
 * {@link instructive.disassemble.RegisterModel} names them.
 */
public interface FrameModel {
    /** The canonical name of the stack pointer: {@code sp}, {@code rsp}. */
    String stackPointer();

    /**
     * The canonical name of the register calls leave the return address in ({@code x30}), if
     * the architecture has one: a frame record stores it with the frame pointer
     * ({@code stp x29, x30, [sp, #0x10]}), which is the frame's bookkeeping, not a spill.
     * Empty on x86-64, whose calls push the return address.
     */
    default Optional<String> linkRegister() {
        return Optional.empty();
    }

    /**
     * The canonical name of the register HotSpot keeps the current thread in: {@code x28},
     * {@code r15}. Memory addressed from it is the runtime's (TLAB top, G1's queue indexes).
     */
    String threadRegister();

    /**
     * Whether {@code instruction} is a safepoint poll: a load from the thread's polling word
     * whose value is discarded ({@code ldr wzr, [x8]}), or a test against it
     * ({@code test dword ptr [r10], eax}).
     */
    boolean isSafepointPoll(Instruction instruction);

    /**
     * Whether {@code instruction} loads the address a safepoint poll reads, from the current
     * thread ({@code ldr x8, [x28, #0x30]}; {@code mov r10, qword ptr [r15 + 0x28]}).
     */
    boolean loadsPollingWord(Instruction instruction);

    /**
     * The registers set up for a call just before it, canonically named: the Java and C
     * calling conventions' arguments, the inline cache register, and the scratch register
     * runtime calls go through ({@code x0}-{@code x9}; {@code rdi}, {@code rsi}, {@code rdx},
     * {@code rcx}, {@code r8}, {@code r9}, {@code rax}, {@code r10}).
     */
    Set<String> callRegisters();

    /**
     * The stack bytes {@code instruction} accesses at a constant offset from the stack pointer
     * ({@code ldp w13, w12, [sp, #0x10]}: 8 bytes at 0x10; {@code mov qword ptr [rsp + 0x8], rcx}:
     * 8 at 8), if it does and they can be told; empty for an access at a variable or scaled
     * offset, or of a vector register whose length isn't known ({@code [sp, #0x1, mul vl]}).
     */
    Optional<StackSlot> stackSlot(Instruction instruction);

    /** Bytes of the frame, at an offset from the stack pointer. */
    record StackSlot(long offset, int length) {
        /** Whether this and {@code other} share a byte. */
        public boolean overlaps(StackSlot other) {
            return offset < other.offset + other.length && other.offset < offset + length;
        }
    }

    /** The model for an {@code os.arch} value, if there is one. */
    static Optional<FrameModel> forArchitecture(String arch) {
        return switch (arch.toLowerCase(Locale.ROOT)) {
            case "aarch64", "arm64" -> Optional.of(new Aarch64FrameModel());
            case "amd64", "x86_64" -> Optional.of(new X86FrameModel());
            default -> Optional.empty();
        };
    }
}
