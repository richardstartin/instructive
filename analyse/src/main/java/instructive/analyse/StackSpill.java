package instructive.analyse;

import instructive.disassemble.Instruction;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * A register's value spilled to a stack slot whose reloads are where the method's samples
 * land: the reloads and the instructions depending on them, a few steps on, hold a large
 * share of the samples, so the spill may be why that code waits.
 *
 * @param spills         the stores that spill the value, ascending: more than one when the slot
 *                       is stored on different ways to a reload (spills of the same slot
 *                       reaching a common reload, transitively)
 * @param registers      the registers they store, canonically named, as first met
 * @param slot           the stack bytes they store to, at an offset from the stack pointer
 * @param reason         why the value was spilled: the register allocator had no register
 *                       for it, or it was kept across a call
 * @param call           for {@link Reason#CALL}, the first call on the way from a spill to a
 *                       reload
 * @param reloads        the reloads it reaches along the paths the samples show are taken,
 *                       most samples first
 * @param samples        the samples on the reloads and their dependents, each counted once
 * @param dependentSteps how many dependencies on from a reload samples are counted
 */
public record StackSpill(List<Instruction> spills, List<String> registers, FrameModel.StackSlot slot, Reason reason,
        Optional<Instruction> call, List<Reload> reloads, long samples, int dependentSteps) {

    /** Why a value was spilled. */
    public enum Reason {
        /**
         * No call comes between a spill and a reload: the register allocator ran out of
         * registers for the values live there.
         */
        REGISTER_PRESSURE,
        /**
         * Every way from the spills to their reloads goes through a call: compiled code keeps no
         * value in a register across a call, so the value is saved in the frame.
         */
        CALL
    }

    /**
     * A reload of the spilled value.
     *
     * @param reload     the instruction reading the slot back (on x86 it may compute with it too)
     * @param reason     why the value was spilled, as far as this reload goes: whether a call
     *                   comes between them on every way from the spills
     * @param dependents the instructions depending on the reload, up to
     *                   {@code dependentSteps} dependencies on, along the paths taken, in
     *                   address order
     * @param samples    the samples on the reload and its dependents
     */
    public record Reload(Instruction reload, Reason reason, List<Instruction> dependents, long samples) {
        public Reload {
            dependents = List.copyOf(dependents);
        }
    }

    public StackSpill {
        spills = List.copyOf(spills);
        registers = List.copyOf(registers);
        reloads = List.copyOf(reloads);
    }

    /** The spills, the call the value is kept across, the reloads and their dependents, in address order. */
    public List<Instruction> instructions() {
        List<Instruction> all = new ArrayList<>(spills);
        call.ifPresent(all::add);
        for (Reload reload : reloads) {
            all.add(reload.reload());
            all.addAll(reload.dependents());
        }
        return all.stream().distinct().sorted(Comparator.comparingLong(Instruction::address)).toList();
    }
}
