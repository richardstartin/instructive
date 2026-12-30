# instructive

instructive is a sampling profiler for the JVM that finds the hottest JIT-compiled
methods and gives you an instruction-level profile of each one: which machine
instructions inside the method the CPU time is spent on.

## Why

Most JVM profilers sample stack traces. On each sample they unwind the stack and
record how the current frame was reached, which answers *"which call paths are
expensive?"*. That is the right question for a lot of performance work, but it stops
at the frame. Once you know a method is hot, a stack trace can't tell you what is
going on inside it: which loop, which load, which branch, or whether the code the JIT
produced is the code you expected.

instructive focuses on what goes on *inside* the frame rather than on how the frame
was reached. It doesn't unwind stacks at all. On each sample it records only the
interrupted program counter, attributed to the compiled method that contains it. That
yields two things:

- **The hottest compiled methods.** Each compilation (method, tier, compile id) is
  counted separately, so a C1 and a C2 version of the same method are distinguished.
- **An instruction profile for each of them.** Samples are counted per instruction, and
  the method's machine code can be fetched and disassembled to read the profile against.

### Goals

- **Lower CPU overhead than a stack trace sampling agent.** The signal handler does no
  unwinding and never reads JVM metadata or the code heap. It does one lookup in a
  lock-free radix tree and two atomic increments.
- **Memory overhead comparable to a stack trace sampling agent.** Instead of storing
  stack traces, instructive keeps a 16-bit counter per possible instruction start in
  live compiled code (every 4 bytes on AArch64, every byte on x86), plus a small header
  and the method's name. Space is reused as methods are unloaded. In a test with heavy
  class churn on AArch64, the storage settled at about 950 KB for 1.2 MB of live
  compiled code.
- **Online use.** This is a similar view to what JMH's `perfasm` profiler gives you
  for a benchmark: hot regions of the generated assembly. JMH does that offline, for
  benchmarks, using external tools. instructive aims to provide it from inside a running
  application, with no external tools, while the application does its real work.

These are design goals. The overheads haven't been benchmarked against other agents yet.

## Example

A tight loop, profiled for a second and recorded to a file:

```java
import instructive.agent.Recorder;
import instructive.agent.Sampler;
import java.nio.file.Path;

public class Example {
    static long hot(long millis) {
        long deadline = System.nanoTime() + millis * 1_000_000, x = 0;
        while (System.nanoTime() < deadline) {
            for (int i = 0; i < 100_000; i++) {
                x = x * 31 + i;
            }
        }
        return x;
    }

    public static void main(String[] args) throws Exception {
        for (int i = 0; i < 100; i++) {
            hot(1); // warm up, so the loop is JIT compiled
        }
        try (Recorder recorder = Recorder.create(Path.of("example.rec"))) {
            Sampler.start();
            long result = hot(1000);
            Sampler.stop();
            recorder.capture();
            if (result == 42) {
                System.out.println(result);
            }
        }
    }
}
```

Run it with the agent jar, then read the recording with the command-line tool (see
[Using it](#using-it)), which disassembles it in a JVM of its own:

```
java --enable-native-access=ALL-UNNAMED -javaagent:agent.jar -cp agent.jar Example.java
instructive hotspots example.rec
instructive profile example.rec 1 --bytes
```

The profile, on an Apple M2 with JDK 25, abridged around the inner loop:

```
#1 Example.hot(J)J
  tier 4 (C2), compile id 1806, 632 bytes at 0x1169874c0, 92 samples
  inferred IPC 0.66: 54 instructions in 82 cycles per iteration of loop +0xd4, iterations overlapped
  lat, rtput: latency and reciprocal throughput in cycles on apple-m2 (identified as apple-m2 (Apple M2))

  offset    bytes        instruction                lat  rtput    count        %
  +0x108    4c e9 7b d3  lsl x12, x10, #5             1   0.50        2    2.17%
  ...
  +0x184    8a 01 0a cb  sub x10, x12, x10            2   1.00        1    1.09%
  +0x188    4a 01 0e 8b  add x10, x10, x14            2   1.00        2    2.17%
  +0x18c    4c e9 7b d3  lsl x12, x10, #5             1   0.50        2    2.17%
  +0x190    8a 01 0a cb  sub x10, x12, x10            2   1.00       10   10.87%
  +0x194    4a 01 0e 8b  add x10, x10, x14            2   1.00        6    6.52%
  +0x198    6e 41 00 11  add w14, w11, #0x10          1   0.25       13   14.13%
  +0x19c    55 01 17 8b  add x21, x10, x23            2   1.00       11   11.96%
  +0x1a0    df 01 0d 6b  cmp w14, w13                 2   1.00       22   23.91%
  +0x1a4    6b f9 ff 54  b.lt 0x116987590 <+0xd0>     0   0.50        2    2.17%
```

How to read it:
- **The inner loop** ends at the back-edge `b.lt ... <+0xd0>`. C2 has unrolled it 16
  times (`add w14, w11, #0x10` steps `i` by 16), and each `x * 31 + i` is a `lsl #5`, a
  `sub` and an `add`.
- **The samples** fall inside the loop, heaviest on the compare at its end. Only sampled
  instructions are listed; `--all` or `--range 0xd0-0x1a8` lists every instruction.
- **`hotspots`** reports the chain of `lsl`/`sub`/`add` carried from one iteration to the
  next as a `LongDependencyChain` finding.

The agent itself never disassembles anything: it records the machine code, and the
`analyse` and `disassemble` jars decode it wherever the recording is read. On x86-64
the instructions are in LLVM's Intel syntax.

## Analysis rules

The `analyse` module has rules that read a method's machine code and instruction profile
and explain what makes a hot loop slow. Each takes the decoded instructions, a register
model and the samples per instruction, and returns its findings hottest first.

| Rule | Finds | Section |
|---|---|---|
| `LongDependencyChainRule` | chains of instructions that each wait for the one before, within an iteration or carried from one iteration to the next, in registers or through memory (a field updated across a call, `hist[x]++`) | [Finding long dependency chains](#finding-long-dependency-chains) |
| `NotUnrolledLoopRule` | hot loops handling one element per iteration, which C2 hasn't unrolled and so can't vectorise | [Finding loops that aren't unrolled](#finding-loops-that-arent-unrolled) |
| `PointerChasingRule` | loops where each load's address comes from the previous iteration's load, as in walking a linked list | [Finding pointer chasing](#finding-pointer-chasing) |
| `FailedCheckRule` | explicit null checks that throw: nulls have been seen there | [Finding null checks that have failed](#finding-null-checks-that-have-failed) |
| `FailedCheckRule` | explicit range checks that throw, or that a loop kept: out-of-bounds indexes have been seen there, or the loop isn't counted | [Finding range checks that have failed](#finding-range-checks-that-have-failed) |
| `UnpredictableBranchRule` | hot loops branching on the data they load, whose samples land where mispredicted branches' would | [Finding unpredictable branches](#finding-unpredictable-branches) |
| `MegamorphicCallRule` | virtual and interface calls dispatching through a vtable or itable stub, whose cost the agent attributes to the call | [Finding megamorphic calls](#finding-megamorphic-calls) |
| `InterpretedCallRule` | a call from compiled code into an interpreted method, through a C2I adapter, which the agent marks | [Finding calls into the interpreter](#finding-calls-into-the-interpreter) |
| `MissedVectorisationRule` | unrolled loops whose copies do the same scalar operations on adjacent elements, which C2 didn't vectorise, often because two arrays might overlap | [Finding missed vectorisation](#finding-missed-vectorisation) |
| `MissedReductionVectorisationRule` | unrolled loops that combine adjacent elements into one accumulator with scalar instructions, a sum or other reduction C2 left scalar | [Finding missed vectorisation in reductions](#finding-missed-vectorisation-in-reductions) |
| `FetchInLoopRule` | hot loops that execute atomic updates, fences, or acquire loads and release stores on every iteration, as `Atomic*`, `LongAdder` and volatile fields compile to | [Finding atomics in hot loops](#finding-atomics-in-hot-loops) |
| `AllocationInLoopRule` | hot loops that allocate from the TLAB: autoboxing, and objects and arrays created per element, that escape analysis didn't remove | [Finding allocation in hot loops](#finding-allocation-in-hot-loops) |
| `CardMarkRule` | hot loops storing references with the Serial and Parallel collectors' card-marking barrier, unconditional or with `-XX:+UseCondCardMark` | [Finding card-marking store barriers](#finding-card-marking-store-barriers) |
| `G1PostBarrierRule` | hot loops where G1's post-barrier has a large share of the samples: references to young objects stored into old ones | [Finding expensive G1 write barriers](#finding-expensive-g1-write-barriers) |
| `SlowInstructionRule` | instructions that cost far more than those around them on the core the profile was taken on (division, square roots, some shuffles), and whether they bound their loop by latency or by throughput | [Finding slow instructions](#finding-slow-instructions) |
| `LowIpcRule` | methods whose hot code (the region `gantt` draws) issues fewer than 2 instructions a cycle on a model of the core the profile was taken on | [Finding low IPC](#finding-low-ipc) |
| `NotEntrantRule` | compiled code HotSpot had made not entrant when the agent copied it: a C1 compilation a higher tier replaced, or C2 code deoptimised, shown as it was before it was marked | [Finding code made not entrant](#finding-code-made-not-entrant) |
| `RegisterSpillRule` | hot loops whose values don't fit in registers: spilled to the stack, or parked in floating point registers nothing floating point uses, because of register pressure or a call in the loop | [Finding register spills](#finding-register-spills) |
| `StackSpillRule` | values spilled to stack slots whose reloads, and the instructions depending on them, hold a large share of the samples, with the slot's offset and why: register pressure, or a value kept across a call | [Finding stack spills where the samples land](#finding-stack-spills-where-the-samples-land) |
| `PrePostLoopRule` | vectorised loops with more than 10% of their samples in the scalar pre-loop and the post-loops C2 compiles around them: trip counts too short for the vector code | [Finding short vectorised loops](#finding-short-vectorised-loops) |

## Finding long dependency chains

An instruction profile shows where the time goes, but not why. One common reason a hot
loop is slow is a long *dependency chain*: each instruction needs the result of the one
before it. A modern core can run several instructions per cycle, but not instructions
that wait on each other, so a loop dominated by one chain runs at the chain's latency
rather than at the core's throughput. The `analyse` module finds such chains
automatically, from the instruction stream and its control flow.

### The hash loop

`Arrays.hashCode(int[])` computes `h = 31 * h + a[i]`. Each element's hash depends on
the previous element's, so however many elements C2 handles per loop iteration, they
form a single chain. With the vectorised intrinsic disabled
(`-XX:-UseVectorizedHashCodeIntrinsic`), C2 on AArch64 unrolls the loop 8 times and
computes `31 * h` as `(h << 5) - h`. The first two of the eight elements look like this:

```
lsl w11, w4, #5         // h << 5            (h is in w4)
ldr w12, [x1, #0x10]    // a[i]
sub w11, w11, w4        // (h << 5) - h      needs the lsl
add w12, w11, w12       // + a[i]            needs the sub and the ldr: h for the next element
lsl w14, w12, #5        //                   needs the add
ldr w11, [x1, #0x14]    // a[i + 1]
sub w12, w14, w12       //                   needs the lsl
add w12, w12, w11       //                   needs the sub and the ldr
...                     // six more elements
add w4, w12, w11        // h for the next iteration
```

### The instruction profile

One second of `Arrays.hashCode` on a 65,536-element array, with every instruction
listed, abridged to the unrolled loop, from
its first instruction to the back-edge `b.lt`, then the safepoint poll:

```
jdk.internal.util.ArraysSupport.hashCode([IIII)I
  tier 4 (C2), compile id 366, 544 bytes at 0x0000000116b1a300, 72 samples

  pc                  bytes        instruction                   count        %
  ...
  0x0000000116b1a3c0  41 c9 22 8b  add x1, x10, w2, sxtw #2          4    5.56%
  0x0000000116b1a3c4  8b 68 1b 53  lsl w11, w4, #5
  0x0000000116b1a3c8  2c 10 40 b9  ldr w12, [x1, #0x10]
  0x0000000116b1a3cc  6b 01 04 4b  sub w11, w11, w4
  0x0000000116b1a3d0  6c 01 0c 0b  add w12, w11, w12
  0x0000000116b1a3d4  8e 69 1b 53  lsl w14, w12, #5
  0x0000000116b1a3d8  2b 14 40 b9  ldr w11, [x1, #0x14]
  0x0000000116b1a3dc  cc 01 0c 4b  sub w12, w14, w12
  0x0000000116b1a3e0  8c 01 0b 0b  add w12, w12, w11                 1    1.39%
  0x0000000116b1a3e4  8e 69 1b 53  lsl w14, w12, #5
  0x0000000116b1a3e8  2b 18 40 b9  ldr w11, [x1, #0x18]
  0x0000000116b1a3ec  cc 01 0c 4b  sub w12, w14, w12
  0x0000000116b1a3f0  8c 01 0b 0b  add w12, w12, w11
  0x0000000116b1a3f4  8b 69 1b 53  lsl w11, w12, #5
  0x0000000116b1a3f8  2e 1c 40 b9  ldr w14, [x1, #0x1c]              1    1.39%
  0x0000000116b1a3fc  6c 01 0c 4b  sub w12, w11, w12
  0x0000000116b1a400  8b 01 0e 0b  add w11, w12, w14
  0x0000000116b1a404  6f 69 1b 53  lsl w15, w11, #5
  0x0000000116b1a408  2c 20 40 b9  ldr w12, [x1, #0x20]              2    2.78%
  0x0000000116b1a40c  eb 01 0b 4b  sub w11, w15, w11
  0x0000000116b1a410  6c 01 0c 0b  add w12, w11, w12
  0x0000000116b1a414  8f 69 1b 53  lsl w15, w12, #5
  0x0000000116b1a418  2b 24 40 b9  ldr w11, [x1, #0x24]              1    1.39%
  0x0000000116b1a41c  ec 01 0c 4b  sub w12, w15, w12
  0x0000000116b1a420  8c 01 0b 0b  add w12, w12, w11
  0x0000000116b1a424  8f 69 1b 53  lsl w15, w12, #5
  0x0000000116b1a428  2b 28 40 b9  ldr w11, [x1, #0x28]              4    5.56%
  0x0000000116b1a42c  ec 01 0c 4b  sub w12, w15, w12
  0x0000000116b1a430  8c 01 0b 0b  add w12, w12, w11
  0x0000000116b1a434  8f 69 1b 53  lsl w15, w12, #5
  0x0000000116b1a438  2b 2c 40 b9  ldr w11, [x1, #0x2c]             59   81.94%
  0x0000000116b1a43c  ec 01 0c 4b  sub w12, w15, w12
  0x0000000116b1a440  42 20 00 11  add w2, w2, #0x8
  0x0000000116b1a444  84 01 0b 0b  add w4, w12, w11
  0x0000000116b1a448  5f 00 00 6b  cmp w2, w0
  0x0000000116b1a44c  ab fb ff 54  b.lt 0x116b1a3c0 <+0xc0>
  0x0000000116b1a450  8b 1b 40 f9  ldr x11, [x28, #0x30]
  0x0000000116b1a454  7f 01 40 b9  ldr wzr, [x11]
  ...
```

The samples are on the loop's loads, and most of all on the eighth element's,
`ldr w11, [x1, #0x2c]` at `+0x138`, with 59 of the 72. Each load's value goes straight
into the `add` that computes the next `h`: the load is part of the chain, and sampling
attributes the chain's cost to it.

### Finding the chain

`DependencyGraph` first builds the method's control flow (`ControlFlowGraph`): basic
blocks, the branches between them, and loops. Here that includes the unrolled loop, which
starts at `+0x0c0` and branches back to it from `+0x14c`. For every register an
instruction reads, it then finds the instructions whose writes can reach it along that
control flow. A write that reaches only round the back-edge is carried from one iteration
to the next. Here `+0x144` writes `w4`, the `h` the next iteration starts from, and
`+0x0c4` and `+0x0cc` read it.

`LongDependencyChainRule` takes the instruction that produces the carried value,
`add w4, w12, w11` at `+0x144`, and walks backwards from it. For each instruction it
follows every operand to the instruction that wrote it within the iteration: from
`+0x144` through `w11` to the load at `+0x138` and through `w12` to the `sub` at
`+0x13c`, and so on back to the start of the loop. Each time the walk reaches a sampled
instruction, it adds that instruction's samples to the chain's total. Instructions on the
longest run that each need the one before, the critical path, are marked `*`:

```
  offset  instruction                   count  total  operands written by
* +0x144  add w4, w12, w11                        0  w11 from +0x138, w12 from +0x13c
* +0x13c  sub w12, w15, w12                       0  w12 from +0x130, w15 from +0x134
  +0x138  ldr w11, [x1, #0x2c]            59     59  x1 from +0x0c0
* +0x134  lsl w15, w12, #5                       59  w12 from +0x130
* +0x130  add w12, w12, w11                      59  w11 from +0x128, w12 from +0x12c
* +0x12c  sub w12, w15, w12                      59  w12 from +0x120, w15 from +0x124
  +0x128  ldr w11, [x1, #0x28]             4     63  x1 from +0x0c0
* +0x124  lsl w15, w12, #5                       63  w12 from +0x120
* +0x120  add w12, w12, w11                      63  w11 from +0x118, w12 from +0x11c
* +0x11c  sub w12, w15, w12                      63  w12 from +0x110, w15 from +0x114
  +0x118  ldr w11, [x1, #0x24]             1     64  x1 from +0x0c0
* +0x114  lsl w15, w12, #5                       64  w12 from +0x110
* +0x110  add w12, w11, w12                      64  w11 from +0x10c, w12 from +0x108
* +0x10c  sub w11, w15, w11                      64  w11 from +0x100, w15 from +0x104
  +0x108  ldr w12, [x1, #0x20]             2     66  x1 from +0x0c0
* +0x104  lsl w15, w11, #5                       66  w11 from +0x100
* +0x100  add w11, w12, w14                      66  w12 from +0x0fc, w14 from +0x0f8
* +0x0fc  sub w12, w11, w12                      66  w11 from +0x0f4, w12 from +0x0f0
  +0x0f8  ldr w14, [x1, #0x1c]             1     67  x1 from +0x0c0
* +0x0f4  lsl w11, w12, #5                       67  w12 from +0x0f0
* +0x0f0  add w12, w12, w11                      67  w11 from +0x0e8, w12 from +0x0ec
* +0x0ec  sub w12, w14, w12                      67  w12 from +0x0e0, w14 from +0x0e4
  +0x0e8  ldr w11, [x1, #0x18]                   67  x1 from +0x0c0
* +0x0e4  lsl w14, w12, #5                       67  w12 from +0x0e0
* +0x0e0  add w12, w12, w11                1     68  w11 from +0x0d8, w12 from +0x0dc
* +0x0dc  sub w12, w14, w12                      68  w12 from +0x0d0, w14 from +0x0d4
  +0x0d8  ldr w11, [x1, #0x14]                   68  x1 from +0x0c0
* +0x0d4  lsl w14, w12, #5                       68  w12 from +0x0d0
* +0x0d0  add w12, w11, w12                      68  w11 from +0x0cc, w12 from +0x0c8
* +0x0cc  sub w11, w11, w4                       68  w11 from +0x0c4, w4 from +0x144 on the previous iteration
  +0x0c8  ldr w12, [x1, #0x10]                   68  x1 from +0x0c0
* +0x0c4  lsl w11, w4, #5                        68  w4 from +0x144 on the previous iteration
  +0x0c0  add x1, x10, w2, sxtw #2         4     72

```

The result:

```
chain: 33 instructions, 72 samples (of 72 in the method); critical path (*): 24 instructions
```

All of the method's 72 samples are on the chain: 67 on the loads, 1 on the arithmetic,
and 4 on the address computation the loads share. The critical path is 24
instructions per iteration, or three per element (`lsl`, `sub`, `add`), each waiting for
the one before. That matches the measured speed: on an Apple M2 the loop runs at about
0.88 ns, roughly 3 cycles, per element, whether the array fits in L1 or not.

### The chain, cycle by cycle

`instructive gantt` draws one iteration of the loop: each instruction is a row, starting
in the cycle it could issue in and as wide as its latency. Bars are coloured by samples.
The bold outline is the loop's one basic block; the fine dashed curves are data dependencies and the fainter dashed line on the right is the back-edge. The costs
are LLVM's Neoverse N1 model: its Apple model, Cyclone's from 2013, gives a register
`add` or `sub` 2 cycles, which would make the chain 5 cycles an element against the 3
measured.

![Gantt chart of the unrolled Arrays.hashCode loop: lsl, sub and add for each element form a staircase 3 cycles a step, while the loads run ahead](docs/images/hash-code-gantt.svg)

The chain is the staircase: `lsl`, `sub`, `add`, one cycle each, eight times, so the carried
`add w4` starts in cycle 26. The loads only need `x1`, so they have all issued by cycle 10
and their values wait for the chain. The load at `+0x138`, with 59 of the 72 samples, has
its value ready by cycle 14, twelve cycles before the `add` that uses it. Its samples are
the chain's cost, attributed to the load, not the load's own.

### Delta decoding

A different chain, from a different loop: delta decoding, where each value is stored as
the difference from the one before. Decoding adds each delta to the previous decoded
value, so every element waits for the one before it:

```java
static void decodeRunning(int[] data) {
    int previous = data[0];
    for (int i = 1; i < data.length; i++) {
        previous += data[i];
        data[i] = previous;
    }
}
```

C2 unrolls this 8 times too, and keeps `previous` in a register. One second of decoding a
65,536-element array, the unrolled loop abridged as before:

```
Delta.decodeRunning([I)V
  tier 4 (C2), compile id 365, 456 bytes at 0x00000001402d6000, 68 samples

  pc                  bytes        instruction                      count        %
  ...
  0x00000001402d6090  4b c9 30 8b  add x11, x10, w16, sxtw #2
  0x00000001402d6094  6d 11 40 b9  ldr w13, [x11, #0x10]
  0x00000001402d6098  cc 01 0d 0b  add w12, w14, w13
  0x00000001402d609c  6c 11 00 b9  str w12, [x11, #0x10]                4    5.88%
  0x00000001402d60a0  6e 15 40 b9  ldr w14, [x11, #0x14]
  0x00000001402d60a4  cc 01 0c 0b  add w12, w14, w12
  0x00000001402d60a8  6c 15 00 b9  str w12, [x11, #0x14]                1    1.47%
  0x00000001402d60ac  6e 19 40 b9  ldr w14, [x11, #0x18]                6    8.82%
  0x00000001402d60b0  cc 01 0c 0b  add w12, w14, w12
  0x00000001402d60b4  6c 19 00 b9  str w12, [x11, #0x18]                5    7.35%
  0x00000001402d60b8  6e 1d 40 b9  ldr w14, [x11, #0x1c]
  0x00000001402d60bc  cc 01 0c 0b  add w12, w14, w12
  0x00000001402d60c0  6c 1d 00 b9  str w12, [x11, #0x1c]                4    5.88%
  0x00000001402d60c4  6e 21 40 b9  ldr w14, [x11, #0x20]
  0x00000001402d60c8  cc 01 0c 0b  add w12, w14, w12
  0x00000001402d60cc  6c 21 00 b9  str w12, [x11, #0x20]                6    8.82%
  0x00000001402d60d0  6e 25 40 b9  ldr w14, [x11, #0x24]                2    2.94%
  0x00000001402d60d4  cd 01 0c 0b  add w13, w14, w12                    2    2.94%
  0x00000001402d60d8  6d 25 00 b9  str w13, [x11, #0x24]                2    2.94%
  0x00000001402d60dc  6e 29 40 b9  ldr w14, [x11, #0x28]                7   10.29%
  0x00000001402d60e0  cc 01 0d 0b  add w12, w14, w13
  0x00000001402d60e4  6c 29 00 b9  str w12, [x11, #0x28]                3    4.41%
  0x00000001402d60e8  6e 2d 40 b9  ldr w14, [x11, #0x2c]                5    7.35%
  0x00000001402d60ec  ce 01 0c 0b  add w14, w14, w12
  0x00000001402d60f0  10 22 00 11  add w16, w16, #0x8                   4    5.88%
  0x00000001402d60f4  6e 2d 00 b9  str w14, [x11, #0x2c]               17   25.00%
  0x00000001402d60f8  1f 02 02 6b  cmp w16, w2
  0x00000001402d60fc  ab fc ff 54  b.lt 0x1402d6090 <+0x90>
  0x00000001402d6100  8b 1b 40 f9  ldr x11, [x28, #0x30]
  ...
```

This time the samples are spread over the loads and stores, with the most, 17 of 68, on
the last store, `str w14, [x11, #0x2c]` at `+0x0f4`. The rule finds one recurrence,
carried through `w14`. It walks back from `add w14, w14, w12` at `+0x0ec`, the
instruction producing the next iteration's `previous`, as before. It also adds the stores
that write out a value the chain produced. A store's operands do different jobs: in
`str w14, [x11, #0x2c]`, `w14` is the value written out, so the store depends on the
chain through it, while `x11` only addresses the destination. So a store joins the chain
through its stored register (marked `(stored)`), not through its address. A store through
`x11` of a value from outside the chain would stay out, even though `x11` comes from the
chain's address computation.

```
  offset  instruction                   count  total  operands written by
  +0x0f4  str w14, [x11, #0x2c]           17     17  x11 from +0x090, w14 (stored) from +0x0ec
* +0x0ec  add w14, w14, w12                      17  w12 from +0x0e0, w14 from +0x0e8
  +0x0e8  ldr w14, [x11, #0x2c]            5     22  x11 from +0x090
  +0x0e4  str w12, [x11, #0x28]            3     25  x11 from +0x090, w12 (stored) from +0x0e0
* +0x0e0  add w12, w14, w13                      25  w13 from +0x0d4, w14 from +0x0dc
  +0x0dc  ldr w14, [x11, #0x28]            7     32  x11 from +0x090
  +0x0d8  str w13, [x11, #0x24]            2     34  x11 from +0x090, w13 (stored) from +0x0d4
* +0x0d4  add w13, w14, w12                2     36  w12 from +0x0c8, w14 from +0x0d0
  +0x0d0  ldr w14, [x11, #0x24]            2     38  x11 from +0x090
  +0x0cc  str w12, [x11, #0x20]            6     44  x11 from +0x090, w12 (stored) from +0x0c8
* +0x0c8  add w12, w14, w12                      44  w12 from +0x0bc, w14 from +0x0c4
  +0x0c4  ldr w14, [x11, #0x20]                  44  x11 from +0x090
  +0x0c0  str w12, [x11, #0x1c]            4     48  x11 from +0x090, w12 (stored) from +0x0bc
* +0x0bc  add w12, w14, w12                      48  w12 from +0x0b0, w14 from +0x0b8
  +0x0b8  ldr w14, [x11, #0x1c]                  48  x11 from +0x090
  +0x0b4  str w12, [x11, #0x18]            5     53  x11 from +0x090, w12 (stored) from +0x0b0
* +0x0b0  add w12, w14, w12                      53  w12 from +0x0a4, w14 from +0x0ac
  +0x0ac  ldr w14, [x11, #0x18]            6     59  x11 from +0x090
  +0x0a8  str w12, [x11, #0x14]            1     60  x11 from +0x090, w12 (stored) from +0x0a4
* +0x0a4  add w12, w14, w12                      60  w12 from +0x098, w14 from +0x0a0
  +0x0a0  ldr w14, [x11, #0x14]                  60  x11 from +0x090
  +0x09c  str w12, [x11, #0x10]            4     64  x11 from +0x090, w12 (stored) from +0x098
* +0x098  add w12, w14, w13                      64  w13 from +0x094, w14 from +0x0ec on the previous iteration
  +0x094  ldr w13, [x11, #0x10]                  64  x11 from +0x090
  +0x090  add x11, x10, w16, sxtw #2             64
```

```
chain: 25 instructions, 64 samples (of 68 in the method); critical path (*): 8 instructions
```

The critical path is one `add` per element, each adding a delta to the previous
element's result: delta decoding's dependency, and nothing else. The loads bring in the
deltas and the stores write out the decoded values, so 64 of the 68 samples are on the
chain. The other 4 are on the loop counter's `add w16, w16, #0x8`, which the chain neither
reads nor feeds.

Written as `data[i] += data[i - 1]` instead, the same decoding isn't found. C2 keeps the
running value in a register within an iteration, but each iteration starts by reloading
the previous element from the array (`ldp w13, w12, [x11, #0xc]`). The dependency from
one iteration to the next goes through a store and a load at an address that moves with
the loop, which the analysis doesn't match (see [Through memory](#through-memory)), and the
8 `add`s within an iteration are below the straight-line threshold.

The rule reports chains like this one as `LOOP_CARRIED` findings when the critical path is
at least 8 instructions. It also reports straight-line chains, of at least 16 instructions
within one pass through the code. With samples, a straight-line chain only runs along the
paths they show were taken: at a branch, an arm with no samples whose sibling has some
didn't run, so no chain goes into it or through a value that reaches only by way of it.
Findings are ranked by the samples on their instructions:

```java
List<Instruction> code = new Aarch64Disassembler().decodeAll(profile.machineCode().orElseThrow(), profile.address());
List<DependencyChain> chains = new LongDependencyChainRule().apply(
        code, new Aarch64RegisterModel(), i -> profile.count((int) (i.address() - profile.address())));
DependencyChain chain = chains.get(0);
chain.instructions();     // the 33 instructions the carried h depends on
chain.criticalPath();     // the 24 that must run one after another
chain.samples();          // 72
```

### Through memory

A value can also be carried round a loop through memory: stored in one iteration and
loaded from the same address in the next. The core forwards the store's data to the load,
but the load still waits for the store, so store-to-load forwarding (around 4-5 cycles on
current cores) joins the cycle. Two common cases:

```java
void accumulateAfterCall(int[] a) {     // weight(int) kept out of line
    for (int i = 0; i < a.length; i++) {
        int w = weight(a[i]);
        total += w;                     // a field: loaded after the call, stored back
    }
}

static void histogram(byte[] data, int[] hist) {
    for (int i = 0; i < data.length; i++) {
        hist[data[i] & 0xff]++;
    }
}
```

The call keeps `total` in memory: it might read or write the field. On an M2 (JDK 25) the
loop takes 2.33 ns an element. The histogram's speed depends on its data: 0.37 ns an
element over random bytes, 2.01 when 7 in 8 are the same, because then each update loads
what the last one stored. C2 unrolls it 4 times, and the copies wait for each other:

```
  +0xa4     ldr w17, [x13, #0x10]       4
  +0xac     add w16, w17, #0x1
  +0xb4     str w16, [x13, #0x10]      36
  +0xc0     ldr w16, [x17, #0x10]       2
  +0xc8     add w16, w16, #0x1
  +0xd0     str w16, [x17, #0x10]      52
```

The rule matches addresses that don't change within the loop. An address is a root (a
register the loop doesn't write, followed back through address arithmetic, or a pointer
loaded from a slot the loop doesn't store to, such as `this` in a spill slot across a
call: `[[sp] + 0x10]`) plus a displacement. An index loaded from memory in the iteration
(`hist[data[i]]`) is matched too, as a location that is the same only when the indexes
repeat: those findings say so. Indexes the loop counts (`a[i]`, `a[i - 1]`) aren't matched.
The rule leaves out recurrences carried by stack slots, the runtime's thread structures
(TLAB top, G1's queues) and cycles of plain copies. `RegisterSpillRule` reports spills.

A straight-line chain follows a value through a spill and its reload when no call comes
between them. A value C2 spilled because it ran out of registers is still on its chain,
and the reload waits for the store to be forwarded. A value saved across a call isn't:
C2 might store the next input position at `[rsp + 0x14]`, call an arraycopy stub, then
reload the position to address the next input word, and no chain of dependent
instructions runs through the call. A change of the stack pointer between the spill and
the reload also breaks the link. The reload's store is found along the paths taken, like
the registers' writes. Recurrences and the dependencies other rules use follow no spill.

On `MethodGraphs.memoryDependencies(false)`, `memoryDependencies(i)` gives the stores
that can reach load `i` in one pass. `loopCarriedMemoryDependencies(i)` gives those that
can reach it only across a retreating edge. At a join there can be several possible
writers. The sample counts alone don't tell which path a particular execution took.

`hotspots` reports both kernels as follows.

```
#1 MemoryKernels.histogramRepeated([B[I)V
   inferred IPC 5.82: 32 instructions in 5.50 cycles per iteration of loop +0x90, iterations overlapped; 0.89 (36 cycles) if its indexed updates repeat their indexes, each waiting for the last one's store (hist[x]++ with one key)
   LongDependencyChain: loop +0x90: recurrence of 12 dependent instructions carried through memory at [x2 + 4*? + 0x10] when its indexes repeat (+0xa4 ldr, +0xac add, +0xb4 str, +0xc0 ldr, +0xc8 add, +0xd0 str, ... (12 in all)): an update of the element the last one updated waits for its store to be forwarded; 164 of the loop's 164 samples on its 21 instructions
#2 MemoryKernels.accumulateAfterCall([I)V
   inferred IPC 1.60: 16 instructions in 10 cycles per iteration of loop +0x74, iterations overlapped
   LongDependencyChain: loop +0x74: recurrence of 3 dependent instructions carried through memory at [[sp] + 0x10] (+0x94 ldr, +0x98 add, +0xa0 str): each iteration loads what the last one stored, waiting for the store to be forwarded; 13 of the loop's 93 samples on its 4 instructions
```

A memory recurrence is reported from one instruction (x86 updates memory in place:
`add qword ptr [r11 + 0x10], r10`), since forwarding is the cost. The inferred IPC (see
[Finding low IPC](#finding-low-ipc)) has a load wait for the last store to the same exact
address; for indexed locations it gives a second figure, as if every update hit the same
element. The model's 5.5 and 36 cycles per 4 elements compare with about 5.2 and 28
measured.

Condition flags are left out, so a compare followed by a branch isn't counted as a data
dependency. Register usage is modelled for AArch64 (`Aarch64RegisterModel`) and
x86-64 (`X86RegisterModel`). Every rule works on both: what a rule needs to recognise in
one architecture's instructions (a null check, an inline cache call, an induction
variable's step...) is in a model per rule and architecture, such as
`Aarch64CheckModel`/`X86CheckModel` for `FailedCheckRule`, each with a
`forArchitecture(os.arch)`.

## Finding loops that aren't unrolled

C2 unrolls counted loops: it copies the body several times per iteration, so the loop's
overhead (the counter, the compare and branch, any range check) is paid once for several
elements, and the CPU gets several elements' work to overlap. Unrolling is also where
vectorisation starts. C2's superword pass looks for isomorphic operations in the unrolled
copies (the same operation on adjacent elements) and packs them into vector
instructions. A loop that isn't unrolled can't be vectorised.

C2 only unrolls loops it can treat as counted: an `int` counter stepped by a constant up
to a limit that doesn't change. A method call in the condition that isn't inlined breaks
that, because C2 can't know what it returns next time. (A `long` counter doesn't, from
JDK 17 on: C2 splits the loop into an outer loop around an inner one counted by an `int`,
and unrolls that.)

### Vectorised, and not

The same kernel, `c[i] = a[i] + b[i]`, with two conditions. With `limit` kept out of line
(`-XX:CompileCommand=dontinline`), as a large method would be:

```java
static void add(int[] a, int[] b, int[] c) {
    for (int i = 0; i < a.length; i++) {
        c[i] = a[i] + b[i];
    }
}

static int limit(int[] a) {
    return a.length;
}

static void addWithCallInCondition(int[] a, int[] b, int[] c) {
    for (int i = 0; i < limit(a); i++) {
        c[i] = a[i] + b[i];
    }
}
```

On 4,096-element arrays, on an Apple M2:

| | JDK 17 (Linux) | JDK 21 (Linux) | JDK 25 (Linux) | JDK 25 (macOS) |
|---|---|---|---|---|
| `add` | 0.066 ns/element | 0.067 | 0.066 | 0.063 |
| `addWithCallInCondition` | 3.70 ns/element | 3.78 | 3.62 | 1.86 |

C2 vectorises `add`. Here is its main loop on JDK 25, from the instruction profile:
8 copies of a 4-lane vector add, so 32 elements per iteration (`add w11, w18, #0x20`).
`ldr q` and `str q` move 4 `int`s at a time. The disassembler doesn't print vector
instructions yet; the `.word 0x4eb18610` is `add v16.4s, v16.4s, v17.4s`.

```
Vec.add([I[I[I)V
  tier 4 (C2), compile id 334, 680 bytes at 0x0000ffff73f63a80, 91 samples

  pc                  bytes        instruction                         count        %
  ...
  0x0000ffff73f63b60  f2 03 0b 2a  mov w18, w11
  0x0000ffff73f63b64  4b 7e 7e 93  sbfiz x11, x18, #2, #32                 1    1.10%
  0x0000ffff73f63b68  cf 01 0b 8b  add x15, x14, x11
  0x0000ffff73f63b6c  50 00 0b 8b  add x16, x2, x11
  0x0000ffff73f63b70  f0 05 c0 3d  ldr q16, [x15, #0x10]
  0x0000ffff73f63b74  11 06 c0 3d  ldr q17, [x16, #0x10]
  0x0000ffff73f63b78  10 86 b1 4e  .word 0x4eb18610
  0x0000ffff73f63b7c  6b 00 0b 8b  add x11, x3, x11
  0x0000ffff73f63b80  70 05 80 3d  str q16, [x11, #0x10]
  0x0000ffff73f63b84  10 0a c0 3d  ldr q16, [x16, #0x20]
  0x0000ffff73f63b88  f1 09 c0 3d  ldr q17, [x15, #0x20]
  0x0000ffff73f63b8c  10 86 b1 4e  .word 0x4eb18610
  0x0000ffff73f63b90  70 09 80 3d  str q16, [x11, #0x20]
  0x0000ffff73f63b94  10 0e c0 3d  ldr q16, [x16, #0x30]                   3    3.30%
  0x0000ffff73f63b98  f1 0d c0 3d  ldr q17, [x15, #0x30]                  10   10.99%
  0x0000ffff73f63b9c  10 86 b1 4e  .word 0x4eb18610
  0x0000ffff73f63ba0  70 0d 80 3d  str q16, [x11, #0x30]                   1    1.10%
  0x0000ffff73f63ba4  10 12 c0 3d  ldr q16, [x16, #0x40]                   1    1.10%
  0x0000ffff73f63ba8  f1 11 c0 3d  ldr q17, [x15, #0x40]                   1    1.10%
  0x0000ffff73f63bac  10 86 b1 4e  .word 0x4eb18610
  0x0000ffff73f63bb0  70 11 80 3d  str q16, [x11, #0x40]
  0x0000ffff73f63bb4  10 16 c0 3d  ldr q16, [x16, #0x50]
  0x0000ffff73f63bb8  f1 15 c0 3d  ldr q17, [x15, #0x50]
  0x0000ffff73f63bbc  10 86 b1 4e  .word 0x4eb18610
  0x0000ffff73f63bc0  70 15 80 3d  str q16, [x11, #0x50]                   7    7.69%
  0x0000ffff73f63bc4  10 1a c0 3d  ldr q16, [x16, #0x60]                   5    5.49%
  0x0000ffff73f63bc8  f1 19 c0 3d  ldr q17, [x15, #0x60]                  10   10.99%
  0x0000ffff73f63bcc  10 86 b1 4e  .word 0x4eb18610                        1    1.10%
  0x0000ffff73f63bd0  70 19 80 3d  str q16, [x11, #0x60]
  0x0000ffff73f63bd4  f0 1d c0 3d  ldr q16, [x15, #0x70]
  0x0000ffff73f63bd8  11 1e c0 3d  ldr q17, [x16, #0x70]
  0x0000ffff73f63bdc  10 86 b1 4e  .word 0x4eb18610
  0x0000ffff73f63be0  70 1d 80 3d  str q16, [x11, #0x70]                   5    5.49%
  0x0000ffff73f63be4  f0 21 c0 3d  ldr q16, [x15, #0x80]                   2    2.20%
  0x0000ffff73f63be8  11 22 c0 3d  ldr q17, [x16, #0x80]                  17   18.68%
  0x0000ffff73f63bec  10 86 b1 4e  .word 0x4eb18610
  0x0000ffff73f63bf0  70 21 80 3d  str q16, [x11, #0x80]                  24   26.37%
  0x0000ffff73f63bf4  4b 82 00 11  add w11, w18, #0x20
  0x0000ffff73f63bf8  7f 01 0c 6b  cmp w11, w12
  0x0000ffff73f63bfc  2b fb ff 54  b.lt 0xffff73f63b60 <+0xe0>
  ...
```

`addWithCallInCondition` does one element per iteration, with each array's range checked
every time (`cmp`/`b.hs`), the arrays and their lengths spilled to the stack and reloaded
around the call, and the call itself:

```
Vec.addWithCallInCondition([I[I[I)V
  tier 4 (C2), compile id 323, 536 bytes at 0x0000ffff97f63980, 43 samples

  pc                  bytes        instruction                     count        %
  ...
  0x0000ffff97f639e0  08 00 00 14  b 0xffff97f63a00 <+0x80>
  0x0000ffff97f639e4  1f 20 03 d5  nop
  0x0000ffff97f639e8  1f 20 03 d5  nop
  0x0000ffff97f639ec  1f 20 03 d5  nop
  0x0000ffff97f639f0  ee 3f 40 a9  ldp x14, x15, [sp]
  0x0000ffff97f639f4  f2 0b 40 f9  ldr x18, [sp, #0x10]
  0x0000ffff97f639f8  f1 43 43 29  ldp w17, w16, [sp, #0x18]
  0x0000ffff97f639fc  e2 23 40 b9  ldr w2, [sp, #0x20]                18   41.86%
  0x0000ffff97f63a00  aa 7f 7e 93  sbfiz x10, x29, #2, #32
  0x0000ffff97f63a04  eb 01 0a 8b  add x11, x15, x10
  0x0000ffff97f63a08  cc 01 0a 8b  add x12, x14, x10
  0x0000ffff97f63a0c  bf 03 11 6b  cmp w29, w17
  0x0000ffff97f63a10  82 03 00 54  b.hs 0xffff97f63a80 <+0x100>
  0x0000ffff97f63a14  8d 11 40 b9  ldr w13, [x12, #0x10]               5   11.63%
  0x0000ffff97f63a18  bf 03 10 6b  cmp w29, w16
  0x0000ffff97f63a1c  22 04 00 54  b.hs 0xffff97f63aa0 <+0x120>
  0x0000ffff97f63a20  6c 11 40 b9  ldr w12, [x11, #0x10]              12   27.91%
  0x0000ffff97f63a24  8c 01 0d 0b  add w12, w12, w13
  0x0000ffff97f63a28  bf 03 02 6b  cmp w29, w2
  0x0000ffff97f63a2c  c2 04 00 54  b.hs 0xffff97f63ac4 <+0x144>
  0x0000ffff97f63a30  4a 02 0a 8b  add x10, x18, x10
  0x0000ffff97f63a34  4c 11 00 b9  str w12, [x10, #0x10]
  0x0000ffff97f63a38  ee 3f 00 a9  stp x14, x15, [sp]
  0x0000ffff97f63a3c  f2 0b 00 f9  str x18, [sp, #0x10]
  0x0000ffff97f63a40  f1 43 03 29  stp w17, w16, [sp, #0x18]
  0x0000ffff97f63a44  e2 23 00 b9  str w2, [sp, #0x20]                 1    2.33%
  0x0000ffff97f63a48  bd 07 00 11  add w29, w29, #0x1
  0x0000ffff97f63a4c  e1 03 0e aa  mov x1, x14
  0x0000ffff97f63a50  6c fe ff 97  bl 0xffff97f63400
  0x0000ffff97f63a54  1f 20 03 d5  nop                                 6   13.95%
  0x0000ffff97f63a58  9f 39 80 f2  movk xzr, #0x1cc
  0x0000ffff97f63a5c  1f 20 80 f2  movk xzr, #0x100                    1    2.33%
  0x0000ffff97f63a60  bf 03 00 6b  cmp w29, w0
  0x0000ffff97f63a64  6b fc ff 54  b.lt 0xffff97f639f0 <+0x70>
  ...
```

### The rule

`NotUnrolledLoopRule` reports hot loops that process one element per iteration. For each
innermost loop with at least 10% of the method's samples, it finds the induction
variables: recurrences made only of adding or subtracting a constant and moving between
registers. Here that's `w29`, stepped by `add w29, w29, #0x1` at `+0x0c8`. It then works
out what a step covers from how the variable is used:

- as an index, scaled or extended in an operand (`add x10, x11, w13, sxtw #2`) or by an
  instruction of its own (`sbfiz x10, x29, #2, #32` at `+0x080`), a step counts
  elements;
- as the base register of a load or store, it counts bytes, so a step of one register's
  width is one element.

A loop is reported if every induction variable classified that way covers one element.
In `add`, the vector loop's `w18` is scaled by `sbfiz` too, but steps by 32, so it isn't
reported. Neither are the scalar loops C2 puts before and after it to reach an aligned
start and finish the remainder: they step by one, but have few samples.

```java
List<Instruction> code = new Aarch64Disassembler().decodeAll(profile.machineCode().orElseThrow(), profile.address());
List<NotUnrolledLoop> loops = new NotUnrolledLoopRule(new Aarch64InductionModel()).apply(
        code, new Aarch64RegisterModel(), i -> profile.count((int) (i.address() - profile.address())));
NotUnrolledLoop loop = loops.get(0);
loop.header();             // the address of +0x080
loop.inductionVariable();  // x29
loop.step();               // 1
loop.calls();              // the bl at +0x0d0
loop.samples();            // 43, all of the method's
```

The finding lists the loop's calls, since a call that isn't inlined is the usual reason,
and whether the induction variable is 64-bit.

On x86-64 (`X86InductionModel`) the step is `inc ebp` or `add ecx, 0x10`, and the index is
used in a memory operand, often a load folded into an arithmetic instruction
(`add eax, dword ptr [rsi + 4*rbp + 0x10]`), or sign-extended first (`movsxd`). The same
two loops on JDK 25 (Linux, under Rosetta) are found, stepping `ebp` by one around the
call to `limit`, and `sum` (unrolled 16 times, `add ecx, 0x10`) and `add` (vectorised,
`paddd`) aren't.

## Finding pointer chasing

Walking a linked structure, each load's address is the result of the load before it:
`node = node.next`. An array walk computes every address from an index, so the CPU can
issue many loads at once and the prefetcher can run ahead; a pointer chase can't start a
load until the previous one has completed. The loop runs at the latency of its loads,
and a cache miss on one node stalls everything after it.

### LinkedList

Summing the same 4,096 `Integer`s, through the same `List` interface:

```java
static int sum(List<Integer> list) {
    int sum = 0;
    for (int value : list) {
        sum += value;
    }
    return sum;
}
```

| | JDK 17 (Linux) | JDK 21 (Linux) | JDK 25 (Linux) | JDK 25 (macOS) |
|---|---|---|---|---|
| `ArrayList` | 0.35 ns/element | 0.36 | 0.35 | 0.35 |
| `LinkedList` | 1.33 ns/element | 1.26 | 1.26 | 1.84 |

C2 inlines the iterator and unrolls the `LinkedList` loop twice, so each iteration follows
`next` twice. Here is the loop from the JDK 25 profile on Linux, where the small heap
uses compressed references that need no decoding:

```
Chase.sum(Ljava/util/List;)I
  tier 4 (C2), compile id 339, 1000 bytes at 0x0000ffffa3f63e80, 99 samples

  pc                  bytes        instruction                         count        %
  ...
  0x0000ffffa3f63f80  e5 03 06 2a  mov w5, w6
  0x0000ffffa3f63f84  11 12 40 b9  ldr w17, [x16, #0x10]
  0x0000ffffa3f63f88  0e 0e 40 b9  ldr w14, [x16, #0xc]                    1    1.01%
  0x0000ffffa3f63f8c  c3 09 40 b9  ldr w3, [x14, #0x8]                    56   56.57%
  0x0000ffffa3f63f90  7f 00 0d 6b  cmp w3, w13                             4    4.04%
  0x0000ffffa3f63f94  21 0c 00 54  b.ne 0xffffa3f64118 <+0x298>
  0x0000ffffa3f63f98  30 12 40 b9  ldr w16, [x17, #0x10]
  0x0000ffffa3f63f9c  ce 0d 40 b9  ldr w14, [x14, #0xc]
  0x0000ffffa3f63fa0  22 0e 40 b9  ldr w2, [x17, #0xc]                    13   13.13%
  0x0000ffffa3f63fa4  c0 01 00 0b  add w0, w14, w0
  0x0000ffffa3f63fa8  62 03 00 34  cbz w2, 0xffffa3f64014 <+0x194>
  0x0000ffffa3f63fac  43 08 40 b9  ldr w3, [x2, #0x8]                      5    5.05%
  0x0000ffffa3f63fb0  7f 00 0a 6b  cmp w3, w10
  0x0000ffffa3f63fb4  ee 03 02 aa  mov x14, x2
  0x0000ffffa3f63fb8  c1 0a 00 54  b.ne 0xffffa3f64110 <+0x290>
  0x0000ffffa3f63fbc  c2 0d 40 b9  ldr w2, [x14, #0xc]                    13   13.13%
  0x0000ffffa3f63fc0  a6 08 00 11  add w6, w5, #0x2                        5    5.05%
  0x0000ffffa3f63fc4  40 00 00 0b  add w0, w2, w0
  0x0000ffffa3f63fc8  df 00 01 6b  cmp w6, w1
  0x0000ffffa3f63fcc  ab fd ff 54  b.lt 0xffffa3f63f80 <+0x100>            1    1.01%
  ...
```

`node.next` is loaded at `+0x104` into `w17`, and loaded again from that node at
`+0x118`, into `w16`: the register the next iteration loads from. Hanging off each node
are the loads of its `item` (`+0x108`, `+0x120`), the `Integer`'s class word, checked
before the cast (`+0x10c`, `+0x12c`), and its `value` (`+0x11c`, `+0x13c`). Each of those
waits on the node, and the first class check alone has 56 of the 99 samples.

With a heap that needs shifted compressed references (macOS here), each reference is
decoded with `lsl #3` before it can be used as an address, and that is on the chase too:

```
Chase.sum(Ljava/util/List;)I
  tier 4 (C2), compile id 372, 1040 bytes at 0x000000011494e340, 86 samples

  pc                  bytes        instruction                      count        %
  ...
  0x000000011494e440  e4 03 02 2a  mov w4, w2
  0x000000011494e444  31 f0 7d d3  lsl x17, x1, #3
  0x000000011494e448  2c 12 40 b9  ldr w12, [x17, #0x10]
  0x000000011494e44c  31 0e 40 b9  ldr w17, [x17, #0xc]
  0x000000011494e450  31 f2 7d d3  lsl x17, x17, #3
  0x000000011494e454  22 0a 40 b9  ldr w2, [x17, #0x8]                 42   48.84%
  0x000000011494e458  5f 00 0f 6b  cmp w2, w15
  0x000000011494e45c  85 f1 7d d3  lsl x5, x12, #3                      1    1.16%
  0x000000011494e460  e1 0c 00 54  b.ne 0x11494e5fc <+0x2bc>            2    2.33%
  0x000000011494e464  a1 10 40 b9  ldr w1, [x5, #0x10]                  4    4.65%
  0x000000011494e468  a2 0c 40 b9  ldr w2, [x5, #0xc]                   1    1.16%
  0x000000011494e46c  27 0e 40 b9  ldr w7, [x17, #0xc]                 10   11.63%
  0x000000011494e470  51 f0 7d d3  lsl x17, x2, #3
  0x000000011494e474  e0 00 00 0b  add w0, w7, w0                       1    1.16%
  0x000000011494e478  71 03 00 b4  cbz x17, 0x11494e4e4 <+0x1a4>
  0x000000011494e47c  27 0a 40 b9  ldr w7, [x17, #0x8]                  9   10.47%
  0x000000011494e480  ff 00 0d 6b  cmp w7, w13                          1    1.16%
  0x000000011494e484  81 0b 00 54  b.ne 0x11494e5f4 <+0x2b4>
  0x000000011494e488  22 0e 40 b9  ldr w2, [x17, #0xc]                 11   12.79%
  0x000000011494e48c  40 00 00 0b  add w0, w2, w0
  0x000000011494e490  82 08 00 11  add w2, w4, #0x2                     1    1.16%
  0x000000011494e494  5f 00 06 6b  cmp w2, w6                           3    3.49%
  0x000000011494e498  4b fd ff 54  b.lt 0x11494e440 <+0x100>
  ...
```

### The rule

`PointerChasingRule` looks for a loop-carried recurrence (see the dependency chains
above) with a load on its cycle. A load only reads registers to form its address, so a
load on the cycle has its address computed from the value the previous iteration carried
in, whether as a base (`node.next`) or an index (`i = next[i]`). Decoding and register
moves on the way are part of the cycle. For each, it reports:

- the cycle and the loads on it, one per step of the chase;
- the dereferences: the other loads in the loop whose address comes from the chase,
  such as the `item`, class word and `value` loads above;
- the loop's samples, and the samples on the chase and everything in the loop that
  depends on it: the dereferences, and the instructions using what they load. A stalled
  load's samples often land on the instruction waiting for it instead (skid), and how
  far depends on the CPU: on one CI runner's Neoverse cores, 20 of this loop's samples
  were on the `cmp` after the first class word's load, where the M2 puts them on the
  load itself.

Loops with less than 10% of the method's samples, like the one-node loop C2 adds to
finish an odd count, aren't reported. For the Linux profile above:

```java
List<Instruction> code = new Aarch64Disassembler().decodeAll(profile.machineCode().orElseThrow(), profile.address());
List<PointerChase> chases = new PointerChasingRule().apply(
        code, new Aarch64RegisterModel(), i -> profile.count((int) (i.address() - profile.address())));
PointerChase chase = chases.get(0);
chase.carriedRegister();  // x16
chase.cycle();            // ldr w17, [x16, #0x10]; ldr w16, [x17, #0x10]
chase.dereferences();     // 6 loads: each node's item, its class and its value
chase.samples();          // 98, the loop's
chase.chaseSamples();     // 92 of them on the chase and what depends on it: all but the counter's
```

The `ArrayList` loop has no finding: its recurrences are the sum and the index, neither
through a load.

## Finding null checks that have failed

C2 doesn't test references for null. It compiles a field access as a plain load and
relies on the load faulting if the reference is null: an *implicit* null check, which
costs nothing until it fails. When it does fail, the signal handler turns the fault into
the `NullPointerException`. If that happens a few times at the same location, or the
profile recorded a null there before the method was compiled, C2 recompiles the method
with an *explicit* test and branch at that location, and compiles the failure as a throw
of a preallocated exception: C2's fast throw, which has no stack trace
(`-XX:+OmitStackTraceInFastThrow`, the default).

So a test and a branch to a throw before a field access says that nulls have been seen
there. And since those exceptions have no stack trace, it says where the
`NullPointerException`s without one come from.

### Summing boxes

```java
static int sumBoxes(Box[] boxes) {
    int sum = 0;
    for (int i = 0; i < boxes.length; i++) {
        sum += boxes[i].value;
    }
    return sum;
}
```

Compiled by C2 on JDK 25 (Linux), the main loop, unrolled 4 times, loads 4 references
and then each `value` (`ldr w14, [x15, #0xc]`), with no tests:

```
Trap.sumBoxes([LTrap$Box;)I
  tier 4 (C2), compile id 305, 376 bytes at 0x0000ffff93f63340, 96 samples

  pc                  bytes        instruction                       count        %
  ...
  0x0000ffff93f633b0  2e c8 2a 8b  add x14, x1, w10, sxtw #2
  0x0000ffff93f633b4  d0 3d 42 29  ldp w16, w15, [x14, #0x10]
  0x0000ffff93f633b8  d2 19 40 b9  ldr w18, [x14, #0x18]
  0x0000ffff93f633bc  10 0e 40 b9  ldr w16, [x16, #0xc]
  0x0000ffff93f633c0  d1 1d 40 b9  ldr w17, [x14, #0x1c]
  0x0000ffff93f633c4  ee 0d 40 b9  ldr w14, [x15, #0xc]                 13   13.54%
  0x0000ffff93f633c8  52 0e 40 b9  ldr w18, [x18, #0xc]                  9    9.38%
  0x0000ffff93f633cc  0f 00 10 0b  add w15, w0, w16
  0x0000ffff93f633d0  31 0e 40 b9  ldr w17, [x17, #0xc]                 63   65.63%
  0x0000ffff93f633d4  ef 01 0e 0b  add w15, w15, w14
  0x0000ffff93f633d8  ee 01 12 0b  add w14, w15, w18
  0x0000ffff93f633dc  4a 11 00 11  add w10, w10, #0x4
  0x0000ffff93f633e0  c0 01 11 0b  add w0, w14, w17
  0x0000ffff93f633e4  5f 01 0d 6b  cmp w10, w13
  0x0000ffff93f633e8  4b fe ff 54  b.lt 0xffff93f633b0 <+0x70>          11   11.46%
  ...
```

The same method after compiled code has thrown 5 `NullPointerException`s from it. Three
were enough on JDK 17, 21 and 25; fewer left the code unchanged. Each reference is now
tested with `cbz` before it is used, in the code before the loop (`+0x03c`), in each of
the 4 copies in the loop (`+0x088` to `+0x0a0`) and in the loop after it (`+0x0f0`),
and every test branches to `+0x10c`. That loads the preallocated exception (`mov x1`,
`movk`), clears one of its fields, pops the frame and jumps out to the exception handler:

```
Trap.sumBoxes([LTrap$Box;)I
  tier 4 (C2), compile id 313, 520 bytes at 0x0000ffff77f63900, 97 samples

  pc                  bytes        instruction                          count        %
  ...
  0x0000ffff77f63938  2d 10 40 b9  ldr w13, [x1, #0x10]
  0x0000ffff77f6393c  8d 06 00 34  cbz w13, 0xffff77f63a0c <+0x10c>
  0x0000ffff77f63940  6c 0c 00 51  sub w12, w3, #0x3
  0x0000ffff77f63944  ea 03 00 32  orr w10, wzr, #0x1
  0x0000ffff77f63948  a0 0d 40 b9  ldr w0, [x13, #0xc]
  0x0000ffff77f6394c  9f 05 00 71  cmp w12, #0x1
  0x0000ffff77f63950  8d 04 00 54  b.le 0xffff77f639e0 <+0xe0>
  0x0000ffff77f63954  0d f4 81 52  mov w13, #0xfa0
  0x0000ffff77f63958  6e 00 0a 4b  sub w14, w3, w10
  0x0000ffff77f6395c  9f 01 0a 6b  cmp w12, w10
  0x0000ffff77f63960  cb 0d 00 51  sub w11, w14, #0x3
  0x0000ffff77f63964  eb b3 8b 1a  csel w11, wzr, w11, lt
  0x0000ffff77f63968  7f 81 3e 71  cmp w11, #0xfa0
  0x0000ffff77f6396c  ab 81 8b 1a  csel w11, w13, w11, hi
  0x0000ffff77f63970  6e 01 0a 0b  add w14, w11, w10
  0x0000ffff77f63974  1f 20 03 d5  nop
  0x0000ffff77f63978  1f 20 03 d5  nop
  0x0000ffff77f6397c  1f 20 03 d5  nop
  0x0000ffff77f63980  2b c8 2a 8b  add x11, x1, w10, sxtw #2
  0x0000ffff77f63984  6f 11 40 b9  ldr w15, [x11, #0x10]                   20   20.62%
  0x0000ffff77f63988  2f 04 00 34  cbz w15, 0xffff77f63a0c <+0x10c>
  0x0000ffff77f6398c  71 15 40 b9  ldr w17, [x11, #0x14]                   13   13.40%
  0x0000ffff77f63990  f1 03 00 34  cbz w17, 0xffff77f63a0c <+0x10c>         2    2.06%
  0x0000ffff77f63994  70 19 40 b9  ldr w16, [x11, #0x18]                   13   13.40%
  0x0000ffff77f63998  b0 03 00 34  cbz w16, 0xffff77f63a0c <+0x10c>
  0x0000ffff77f6399c  72 1d 40 b9  ldr w18, [x11, #0x1c]                    9    9.28%
  0x0000ffff77f639a0  72 03 00 34  cbz w18, 0xffff77f63a0c <+0x10c>
  0x0000ffff77f639a4  eb 0d 40 b9  ldr w11, [x15, #0xc]
  0x0000ffff77f639a8  31 0e 40 b9  ldr w17, [x17, #0xc]
  0x0000ffff77f639ac  0f 0e 40 b9  ldr w15, [x16, #0xc]                     2    2.06%
  0x0000ffff77f639b0  10 00 0b 0b  add w16, w0, w11
  0x0000ffff77f639b4  10 02 11 0b  add w16, w16, w17
  0x0000ffff77f639b8  4b 0e 40 b9  ldr w11, [x18, #0xc]                    34   35.05%
  0x0000ffff77f639bc  10 02 0f 0b  add w16, w16, w15
  0x0000ffff77f639c0  4a 11 00 11  add w10, w10, #0x4                       2    2.06%
  0x0000ffff77f639c4  00 02 0b 0b  add w0, w16, w11
  0x0000ffff77f639c8  5f 01 0e 6b  cmp w10, w14
  0x0000ffff77f639cc  ab fd ff 54  b.lt 0xffff77f63980 <+0x80>
  0x0000ffff77f639d0  8b 1b 40 f9  ldr x11, [x28, #0x30]
  0x0000ffff77f639d4  7f 01 40 b9  ldr wzr, [x11]
  0x0000ffff77f639d8  5f 01 0c 6b  cmp w10, w12
  0x0000ffff77f639dc  eb fb ff 54  b.lt 0xffff77f63958 <+0x58>
  0x0000ffff77f639e0  5f 01 03 6b  cmp w10, w3
  0x0000ffff77f639e4  ca 02 00 54  b.ge 0xffff77f63a3c <+0x13c>
  0x0000ffff77f639e8  2b c8 2a 8b  add x11, x1, w10, sxtw #2
  0x0000ffff77f639ec  6b 11 40 b9  ldr w11, [x11, #0x10]
  0x0000ffff77f639f0  eb 00 00 34  cbz w11, 0xffff77f63a0c <+0x10c>
  0x0000ffff77f639f4  6c 0d 40 b9  ldr w12, [x11, #0xc]
  0x0000ffff77f639f8  4a 05 00 11  add w10, w10, #0x1
  0x0000ffff77f639fc  00 00 0c 0b  add w0, w0, w12
  0x0000ffff77f63a00  5f 01 03 6b  cmp w10, w3
  0x0000ffff77f63a04  2b ff ff 54  b.lt 0xffff77f639e8 <+0xe8>
  0x0000ffff77f63a08  0d 00 00 14  b 0xffff77f63a3c <+0x13c>
  0x0000ffff77f63a0c  eb 03 1f aa  mov x11, xzr
  0x0000ffff77f63a10  01 a2 83 d2  mov x1, #0x1d10
  0x0000ffff77f63a14  a1 fd bf f2  movk x1, #0xffed, lsl #16
  0x0000ffff77f63a18  01 00 c0 f2  movk x1, #0x0, lsl #32
  0x0000ffff77f63a1c  2a 50 00 91  add x10, x1, #0x14
  0x0000ffff77f63a20  8e 23 41 39  ldrb w14, [x28, #0x48]
  0x0000ffff77f63a24  0e 03 00 35  cbnz w14, 0xffff77f63a84 <+0x184>
  0x0000ffff77f63a28  4b 01 00 b9  str w11, [x10]
  0x0000ffff77f63a2c  fd 7b 42 a9  ldp x29, x30, [sp, #0x20]
  0x0000ffff77f63a30  ff c3 00 91  add sp, sp, #0x30
  0x0000ffff77f63a34  83 04 ee 17  b 0xffff77ae4c40
  ...
```

The tests cost little here: they are predicted, and the loop ran at the same speed. The
finding is the evidence that nulls reach this code.

### The rule

`FailedCheckRule` looks for conditional branches to a failure path: a throw (code that
pops the frame and jumps out of the method without returning) or an uncommon trap
(`mov w1, #request` with a negative request, then a call). A `cbz` or `cbnz` is a null
check if the register it tests is then used as an address, directly or once decoded.
On x86-64 (`X86CheckModel`) the same check is `test edx, edx` then `je`, the throw path
ends `pop rbp` then a `jmp` out of the method, and the trap's request is passed in `esi`
(`mov esi, 0xffffffe4`).
Branches inside the failure paths, like the GC barrier's `cbnz` on the throw path, are
ignored. Checks that share a throw are one bytecode's check, copied by unrolling, so
they are one finding:

```java
List<Instruction> code = new Aarch64Disassembler().decodeAll(profile.machineCode().orElseThrow(), profile.address());
List<FailedCheck> checks = new FailedCheckRule(new Aarch64CheckModel()).apply(
        code, new Aarch64RegisterModel(), i -> profile.count((int) (i.address() - profile.address())));
FailedCheck check = checks.get(0);
check.kind();         // NULL_CHECK
check.failure();      // THROW
check.checks();       // the 6 cbz, at +0x03c, +0x088, +0x090, +0x098, +0x0a0 and +0x0f0
check.failurePath();  // the address of +0x10c
check.inLoop();       // true
check.samples();      // 95 of the method's 97, on the loops containing the checks
```

Null checks that branch to an uncommon trap rather than a throw aren't reported: C2
emits those where it can't fold the check into a load, such as before a cast, which lets
null through, speculating that the reference is never null. The `LinkedList` iteration
above has one, before each `item`'s class check; no null was ever seen there.

## Finding range checks that have failed

C2 removes the range checks from a counted loop: it checks once, before the loop, that
every index the loop will use is in bounds (loop predication), or splits the loop so the
main part needs no checks. When a check has failed, C2 recompiles the method with
explicit checks where it can't rule out failure, branching to a throw like the null
check's. Where it can't eliminate the checks from a loop at all, each iteration checks,
branching to an uncommon trap.

### Summing a prefix

```java
static int sumRange(int[] a, int n) {
    int sum = 0;
    for (int i = 0; i < n; i++) {
        sum += a[i];
    }
    return sum;
}
```

Called only with `n == a.length`, C2 on JDK 25 checks the bounds before the loop with
predicates that trap if they fail, and the loop has no checks. After one call with
`n == a.length + 1` has thrown `ArrayIndexOutOfBoundsException` from compiled code, it
compiles the method differently. The main loop, unrolled 16 times, is still unchecked,
but it now runs to the smaller of `n` and the length (the `csel` at `+0x03c`). An empty
array is tested before it (`cbz w15` at `+0x05c`), and the loop after it, which finishes
the remainder one element at a time, checks every index (`cmp w16, w15` and `b.hs` at
`+0x13c`). Both branch to the throw at `+0x174`:

```
Trap.sumRange([II)I
  tier 4 (C2), compile id 313, 568 bytes at 0x0000ffff8bf63d80, 98 samples

  pc                  bytes        instruction                          count        %
  ...
  0x0000ffff8bf63dac  2f 0c 40 b9  ldr w15, [x1, #0xc]
  0x0000ffff8bf63db0  ea 7d 40 93  sxtw x10, w15
  0x0000ffff8bf63db4  4b 7c 40 93  sxtw x11, w2
  0x0000ffff8bf63db8  7f 01 0a eb  cmp x11, x10
  0x0000ffff8bf63dbc  6a b1 8a 9a  csel x10, x11, x10, lt
  0x0000ffff8bf63dc0  4a 3d 00 d1  sub x10, x10, #0xf
  0x0000ffff8bf63dc4  e8 83 61 b2  mov x8, #-0x80000000
  0x0000ffff8bf63dc8  5f 01 08 eb  cmp x10, x8
  0x0000ffff8bf63dcc  eb 83 61 b2  mov x11, #-0x80000000
  0x0000ffff8bf63dd0  6a b1 8a 9a  csel x10, x11, x10, lt
  0x0000ffff8bf63dd4  f0 03 00 32  orr w16, wzr, #0x1
  0x0000ffff8bf63dd8  f2 03 0a 2a  mov w18, w10
  0x0000ffff8bf63ddc  cf 08 00 34  cbz w15, 0xffff8bf63ef4 <+0x174>
  0x0000ffff8bf63de0  20 10 40 b9  ldr w0, [x1, #0x10]
  0x0000ffff8bf63de4  5f 06 00 71  cmp w18, #0x1
  0x0000ffff8bf63de8  2d 06 00 54  b.le 0xffff8bf63eac <+0x12c>
  0x0000ffff8bf63dec  0e d0 87 52  mov w14, #0x3e80
  0x0000ffff8bf63df0  5f 02 10 6b  cmp w18, w16
  0x0000ffff8bf63df4  4b 02 10 4b  sub w11, w18, w16
  0x0000ffff8bf63df8  eb b3 8b 1a  csel w11, wzr, w11, lt
  0x0000ffff8bf63dfc  08 d0 87 52  mov w8, #0x3e80
  0x0000ffff8bf63e00  7f 01 08 6b  cmp w11, w8
  0x0000ffff8bf63e04  cb 81 8b 1a  csel w11, w14, w11, hi
  0x0000ffff8bf63e08  63 01 10 0b  add w3, w11, w16
  0x0000ffff8bf63e0c  1f 20 03 d5  nop
  0x0000ffff8bf63e10  31 c8 30 8b  add x17, x1, w16, sxtw #2
  0x0000ffff8bf63e14  2a 32 42 29  ldp w10, w12, [x17, #0x10]
  0x0000ffff8bf63e18  0a 00 0a 0b  add w10, w0, w10
  ...                                          (16 loads and adds, no checks)
  0x0000ffff8bf63e7c  2d 4a 40 b9  ldr w13, [x17, #0x48]
  0x0000ffff8bf63e80  4a 01 00 0b  add w10, w10, w0
  0x0000ffff8bf63e84  2c 4e 40 b9  ldr w12, [x17, #0x4c]                   93   94.90%
  0x0000ffff8bf63e88  4b 01 0d 0b  add w11, w10, w13
  0x0000ffff8bf63e8c  10 42 00 11  add w16, w16, #0x10
  0x0000ffff8bf63e90  60 01 0c 0b  add w0, w11, w12
  0x0000ffff8bf63e94  1f 02 03 6b  cmp w16, w3
  0x0000ffff8bf63e98  cb fb ff 54  b.lt 0xffff8bf63e10 <+0x90>
  0x0000ffff8bf63e9c  8a 1b 40 f9  ldr x10, [x28, #0x30]                    1    1.02%
  0x0000ffff8bf63ea0  5f 01 40 b9  ldr wzr, [x10]
  0x0000ffff8bf63ea4  1f 02 12 6b  cmp w16, w18
  0x0000ffff8bf63ea8  4b fa ff 54  b.lt 0xffff8bf63df0 <+0x70>
  0x0000ffff8bf63eac  1f 02 02 6b  cmp w16, w2
  0x0000ffff8bf63eb0  2a 01 00 54  b.ge 0xffff8bf63ed4 <+0x154>
  0x0000ffff8bf63eb4  2a c8 30 8b  add x10, x1, w16, sxtw #2                1    1.02%
  0x0000ffff8bf63eb8  1f 02 0f 6b  cmp w16, w15
  0x0000ffff8bf63ebc  c2 01 00 54  b.hs 0xffff8bf63ef4 <+0x174>
  0x0000ffff8bf63ec0  4b 11 40 b9  ldr w11, [x10, #0x10]
  0x0000ffff8bf63ec4  10 06 00 11  add w16, w16, #0x1
  0x0000ffff8bf63ec8  00 00 0b 0b  add w0, w0, w11
  0x0000ffff8bf63ecc  1f 02 02 6b  cmp w16, w2
  0x0000ffff8bf63ed0  2b ff ff 54  b.lt 0xffff8bf63eb4 <+0x134>
  0x0000ffff8bf63ed4  fd 7b 41 a9  ldp x29, x30, [sp, #0x10]
  0x0000ffff8bf63ed8  ff 83 00 91  add sp, sp, #0x20
  0x0000ffff8bf63edc  88 17 40 f9  ldr x8, [x28, #0x28]
  0x0000ffff8bf63ee0  ff 63 28 eb  cmp sp, x8
  0x0000ffff8bf63ee4  08 05 00 54  b.hi 0xffff8bf63f84 <+0x204>
  0x0000ffff8bf63ee8  c0 03 5f d6  ret
  0x0000ffff8bf63eec  e0 03 1f 2a  mov w0, wzr
  0x0000ffff8bf63ef0  f9 ff ff 17  b 0xffff8bf63ed4 <+0x154>
  0x0000ffff8bf63ef4  eb 03 1f aa  mov x11, xzr
  0x0000ffff8bf63ef8  01 c8 83 d2  mov x1, #0x1e40
  0x0000ffff8bf63efc  a1 fd bf f2  movk x1, #0xffed, lsl #16
  0x0000ffff8bf63f00  01 00 c0 f2  movk x1, #0x0, lsl #32
  0x0000ffff8bf63f04  2a 50 00 91  add x10, x1, #0x14
  0x0000ffff8bf63f08  8e 23 41 39  ldrb w14, [x28, #0x48]
  0x0000ffff8bf63f0c  4e 01 00 35  cbnz w14, 0xffff8bf63f34 <+0x1b4>
  0x0000ffff8bf63f10  4b 01 00 b9  str w11, [x10]
  0x0000ffff8bf63f14  fd 7b 41 a9  ldp x29, x30, [sp, #0x10]
  0x0000ffff8bf63f18  ff 83 00 91  add sp, sp, #0x20
  0x0000ffff8bf63f1c  c9 d9 ed 17  b 0xffff8bada640
  ...
```

Here the checks are outside the hot loop, so they cost almost nothing (1 of 98 samples);
again the finding is the evidence that out-of-bounds indexes reach this code.

### Range checks a loop kept

A loop C2 can't treat as counted keeps its range checks, and each fails to an uncommon
trap with reason `range_check`. `addWithCallInCondition`, in
[Finding loops that aren't unrolled](#finding-loops-that-arent-unrolled), checks each of
its 3 arrays on every iteration (the `b.hs` at `+0x090`, `+0x09c` and `+0x0ac`), and so
does a loop counted by a `long` that indexes with `(int) i`, after each of its unrolled
copies. `FailedCheckRule` reports these too, with the trap request:

```java
check.kind();         // RANGE_CHECK
check.failure();      // TRAP
check.trapRequest();  // -0x1c
check.trapReason();   // 3, range_check
check.trapAction();   // 3, make_not_entrant
check.checks();       // the 3 b.hs
```

A range check is a compare followed by an unsigned branch (`b.hs`, `b.hi`, `b.ls` or
`b.lo`; `jae`, `ja`, `jbe` or `jb` on x86), or a test for zero of a length such a compare
uses (`cbz`; `test r8d, r8d` then `jbe`). Range checks that trap are only
reported in loops: one outside a loop is a single access that nothing could eliminate.
Traps for other reasons, such as the predicates that stand in for eliminated checks,
aren't reported, and neither are the reasons' numbers above 3, which change between JDK
versions.

## Finding unpredictable branches

A branch the CPU predicts wrongly costs a pipeline's worth of work: everything fetched
down the wrong path is thrown away, and the CPU starts again at the right one. A branch
whose direction depends on the data a loop reads, such as a `switch` over the elements
of an array, is only as predictable as the data.

The agent samples on a CPU timer, so it can't see mispredictions directly, only where
the time goes. But a misprediction leaves a mark there: while the CPU refills its
pipeline from the right path, the samples land on that path's first instructions.

### A switch over random data

Each element is hashed, with the hash carried from one element to the next, and then a
`switch` picks one of four operations:

```java
static long dispatch(int[] data) {
    long a = 0, b = 1, c = 2, d = 3, h = 0;
    for (int i = 0; i < data.length; i++) {
        int x = data[i];
        h = (h ^ x) * 0x9E3779B97F4A7C15L;
        h ^= h >>> 29;
        switch (x & 3) {
            case 0 -> a += x * 3L;
            case 1 -> b ^= (long) x << 7;
            case 2 -> c -= x;
            default -> d = Long.rotateLeft(d, x);
        }
    }
    return a + b + c + d + h;
}
```

On 65,536 random values, and on the same values sorted by `x & 3` so the switch goes
the same way for long runs (JDK 25 on an Apple M2):

| | ns/element | samples on the first 2 instructions of each case |
|---|---|---|
| random | 4.72 | 51% |
| sorted | 1.76 | 6% |

With sorted values the hash dominates the loop; with random ones the mispredictions do.
C2 compiles the switch as a decision tree of compares and branches. Here is the loop
with random values: the samples are on the branches and the first instruction of each
case, `lsl x17, x17, #7` (case 1), `neg w8, w3` (the rotate) and `sub x13, x13, x17`
(case 2), not on the hash's `mul`:

```
Work.dispatch([I)J
  tier 4 (C2), compile id 370, 416 bytes at 0x0000000116e6dfc0, 93 samples

  pc                  bytes        instruction                      count        %
  ...
  0x0000000116e6e030  ad 01 11 cb  sub x13, x13, x17                    9    9.68%
  0x0000000116e6e034  42 04 00 11  add w2, w2, #0x1                     7    7.53%
  0x0000000116e6e038  d0 00 10 ca  eor x16, x6, x16
  0x0000000116e6e03c  5f 00 00 6b  cmp w2, w0
  0x0000000116e6e040  0a 03 00 54  b.ge 0x116e6e0a0 <+0xe0>
  0x0000000116e6e044  31 c8 22 8b  add x17, x1, w2, sxtw #2
  0x0000000116e6e048  23 12 40 b9  ldr w3, [x17, #0x10]
  0x0000000116e6e04c  71 7c 40 93  sxtw x17, w3
  0x0000000116e6e050  10 02 11 ca  eor x16, x16, x17
  0x0000000116e6e054  10 7e 0c 9b  mul x16, x16, x12
  0x0000000116e6e058  65 04 00 12  and w5, w3, #0x3
  0x0000000116e6e05c  06 fe 5d d3  lsr x6, x16, #29
  0x0000000116e6e060  bf 04 00 71  cmp w5, #0x1                        11   11.83%
  0x0000000116e6e064  81 00 00 54  b.ne 0x116e6e074 <+0xb4>
  0x0000000116e6e068  31 e2 79 d3  lsl x17, x17, #7                    22   23.66%
  0x0000000116e6e06c  2e 02 0e ca  eor x14, x17, x14
  0x0000000116e6e070  f1 ff ff 17  b 0x116e6e034 <+0x74>
  0x0000000116e6e074  bf 04 00 71  cmp w5, #0x1                         2    2.15%
  0x0000000116e6e078  aa 00 00 54  b.ge 0x116e6e08c <+0xcc>
  0x0000000116e6e07c  c5 00 00 35  cbnz w5, 0x116e6e094 <+0xd4>        23   24.73%
  0x0000000116e6e080  31 06 11 8b  add x17, x17, x17, lsl #1
  0x0000000116e6e084  2a 02 0a 8b  add x10, x17, x10
  0x0000000116e6e088  eb ff ff 17  b 0x116e6e034 <+0x74>
  0x0000000116e6e08c  bf 08 00 71  cmp w5, #0x2                         3    3.23%
  0x0000000116e6e090  00 fd ff 54  b.eq 0x116e6e030 <+0x70>
  0x0000000116e6e094  e8 03 03 4b  neg w8, w3                          16   17.20%
  0x0000000116e6e098  ef 2d c8 9a  ror x15, x15, x8
  0x0000000116e6e09c  e6 ff ff 17  b 0x116e6e034 <+0x74>
  ...
```

With sorted values, 46% of the samples are on the `and w13, w14, #0x3` straight after
the hash, and few on the cases.

### The rule

`UnpredictableBranchRule` looks, in each hot innermost loop, for conditional branches
whose condition depends on a value loaded in the same iteration: for a `b.cond`, the
flag-setting instruction before it (here `cmp w5, #0x1`), for a `cbz` or `tbnz` the
register it tests, traced back through the dependency graph to a load (here
`ldr w3, [x17, #0x10]`, `data[i]`). Only branches choosing between paths inside the
loop count: a range check branching to a trap, or a `break` out of a search, goes one
way until the last time. It then adds up the samples on the first two instructions of
each path those branches lead to, leaving out paths that are just the next compare and
branch of the same decision tree or chain, since those cost the same whether the
branches mispredict or not. It reports the loop if that's at least 25% of its samples:

```java
List<Instruction> code = new Aarch64Disassembler().decodeAll(profile.machineCode().orElseThrow(), profile.address());
List<UnpredictableBranches> loops = new UnpredictableBranchRule(new Aarch64BranchModel()).apply(
        code, new Aarch64RegisterModel(), i -> profile.count((int) (i.address() - profile.address())));
UnpredictableBranches loop = loops.get(0);
loop.branches();       // b.ne, b.ge, cbnz, b.eq: each with its condition (cmp w5, #0x1...) and load
loop.samples();        // 93
loop.landingSamples(); // 47, on the cases' first instructions
loop.landingShare();   // 0.51
```

The sorted loop has the same branches, but only 6% of its samples land on the cases, so
it isn't reported.

On x86-64 (`X86BranchModel`) every `jcc` takes its condition from the nearest instruction
before it that sets the flags (`cmp r9d, 0x1`, `test r9d, r9d`), and a load can be folded
into the compare itself. The same switch on JDK 25 (Linux, under Rosetta on an M2) lands
48% of its samples on the cases over random data and 11% over sorted data, so the
threshold separates them there too.

### If/else chains

The same rule finds an `if`/`else if`/`else` chain over the data, which C2 compiles to
the same kind of code: a compare and a conditional branch per condition.

```java
if (x < 1 << 18) {
    a += x * 3L;
} else if (x < 2 << 18) {
    b ^= (long) x << 7;
} else if (x < 3 << 18) {
    c -= x;
} else {
    d = Long.rotateLeft(d, x);
}
```

| after the same hash | ns/element | samples landing after the branches | reported |
|---|---|---|---|
| four-way chain, random values | 3.94 | 51% | yes: 6 branches (3 conditions, unrolled twice), all on `data[i]` or `data[i + 1]` |
| four-way chain, sorted values | 1.77 | 3% | no |
| `if (x < 1 << 19) a += x; else a -= x;`, random values | 2.55 | 55% | yes |
| `a += x < 1 << 19 ? x : -x;`, random values | 1.79 | | no: on JDK 25 C2 compiles it to `csel`, so there's no branch |

The ternary shows what a conditional select is worth when the data is unpredictable: it
runs as fast as the sorted chain. C2 keeps the branch for the equivalent `if`/`else`,
which costs it 0.76 ns per element here. On JDK 17 and 21 C2 keeps the ternary's branch
too (2.6 ns per element), and the rule reports it; `Math.min` is a `csel` on all three.
x86 is the same with `cmovl` for `csel`: on x86-64 under Rosetta the random chain lands
65% of its samples after its branches, the sorted chain 0%, the two-way `if`/`else` 73%,
and the ternary on JDK 21 77%.

### Where the threshold comes from

Across the switch and the four-way chain on JDK 17, 21 and 25 (Linux, in Docker, and
macOS, all on M2 cores), the loops over random data land 37% to 76% of their samples on
the paths their branches choose between, and the same loops over sorted data 3% to 14%,
so the rule reports a loop at 25% or more (`DEFAULT_MINIMUM_LANDING_SHARE`). Counting
the decision tree's own compares as landing, as a first version did, put a sorted chain
on JDK 17 at 40%: the hash's samples skid onto the chain's first compare.

That threshold is calibrated on M2 cores, and it doesn't carry over to every CPU. On a
GitHub Actions arm64 runner, the same switch over random data puts 42% of its samples on
the hash's first `eor` and only 19% on the cases, so the rule doesn't report it. Which
instruction a timer sample blames for a pipeline refill depends on the core, so on other
CPUs treat the structure the rule finds (the branches on loaded data, which is the same
everywhere) as the finding, and the share as a hint. Sampling the CPU's branch-miss
events would remove the guesswork, where the hardware and the OS allow it.

The share shows that branches mispredict, not that it costs much. With three rounds of
hashing instead of one, the hash's latency hides the mispredictions, so random and
sorted values run equally fast, yet 40% of the random loop's samples still land on the
cases (6% sorted). How far samples skid past a stall also depends on the CPU, and these
measurements are all from an Apple M2, so the threshold may need tuning on other
machines.

## Finding megamorphic calls

A virtual or interface call is cheap while its call site sees one or two receiver types:
C2 inlines the targets behind a check of the receiver's class. With more, C2 calls through
an *inline cache* that ends up at a vtable or itable stub, which looks the target up in
the receiver's class on every call and jumps to it indirectly. That jump goes somewhere
different each time, so it is often mispredicted.

A sampling profiler sees the stub, and a stub doesn't say which call reached it. The agent
does (see [How it works](#how-it-works)): it learns the stubs' addresses from JVMTI, and a
sample taken in one is attributed to the call instruction in the method that called it, so
the cost of the dispatch shows up at the call site in your code.

### An interface call over four types

```java
interface Shape { long area(long x); }
// four final implementations: x * 3, x ^ 0x5555, x + 17, Long.rotateLeft(x, 5)

static long sum(Shape[] shapes) {
    long sum = 0;
    for (int i = 0; i < shapes.length; i++) {
        sum += shapes[i].area(i);
    }
    return sum;
}
```

Over 16,384 shapes drawn at random from one, two or all four of the types, with `sum` kept
out of line:

| receiver types | JDK 17 (Linux) | JDK 21 (Linux) | JDK 25 (Linux) | JDK 25 (macOS) |
|---|---|---|---|---|
| 1 | 0.41 ns/call | 0.41 | 0.41 | 0.40 |
| 2 | 1.01 ns/call | 0.60 | 1.59 | 2.19 |
| 4 | 12.06 ns/call | 12.09 | 11.45 | 11.87 |

With one or two types the call is inlined, and `sum` has all the samples. With four, the
time goes to the dispatch and the callees. Without the attribution, a second of samples
on JDK 25 (Linux) put 3 in `sum`, 7 in stubs and 89 in the four `area` methods: nothing
says which loop the stubs' 7 belong to. With it, there are none left in stubs, and `sum`
has 12:

```
Virtual.sum([LVirtual$Shape;)J
  tier 4 (C2), compile id 331, 344 bytes at 0x0000ffff93f64540, 12 samples

  pc                  bytes        instruction                        count        %
  ...
  0x0000ffff93f645a0  ea 0b 00 f9  str x10, [sp, #0x10]
  0x0000ffff93f645a4  a2 7f 40 93  sxtw x2, w29
  0x0000ffff93f645a8  ea 03 40 f9  ldr x10, [sp]
  0x0000ffff93f645ac  4a 69 22 8b  add x10, x10, x2, uxtx #2
  0x0000ffff93f645b0  4b 11 40 b9  ldr w11, [x10, #0x10]
  0x0000ffff93f645b4  e1 03 0b aa  mov x1, x11
  0x0000ffff93f645b8  09 f4 89 d2  mov x9, #0x4fa0
  0x0000ffff93f645bc  09 80 a4 f2  movk x9, #0x2400, lsl #16
  0x0000ffff93f645c0  e9 ff df f2  movk x9, #0xffff, lsl #32
  0x0000ffff93f645c4  65 d5 ed 97  bl 0xffff93ad9b58                      9   75.00%
  0x0000ffff93f645c8  1f 20 03 d5  nop
  0x0000ffff93f645cc  1f 30 80 f2  movk xzr, #0x180
  0x0000ffff93f645d0  1f 00 80 f2  movk xzr, #0x0
  0x0000ffff93f645d4  ea 0b 40 f9  ldr x10, [sp, #0x10]
  0x0000ffff93f645d8  bd 07 00 11  add w29, w29, #0x1
  0x0000ffff93f645dc  4a 01 00 8b  add x10, x10, x0
  0x0000ffff93f645e0  eb 0b 40 b9  ldr w11, [sp, #0x8]                    3   25.00%
  0x0000ffff93f645e4  bf 03 0b 6b  cmp w29, w11
  0x0000ffff93f645e8  cb fd ff 54  b.lt 0xffff93f645a0 <+0x60>
  ...
```

Each iteration loads `shapes[i]` (`+0x70`), loads the inline cache's data into `x9`
(`mov` and two `movk`s), and calls the stub with the `bl` at `+0x84`, which has 9 of the
12 samples. The `nop` and `movk xzr` after it aren't executed; they record the call
site's metadata. The sum and the length live on the stack across the call
(`str x10, [sp, #0x10]` before, the `ldr`s after), since a call can overwrite every
register that isn't saved.

Not all of the dispatch's cost moves to the call. Each `area` method has most of its
samples on the first instruction the stub jumps to (on macOS, 12 of `A.area`'s 14, with
none on the `add` that does its work): that is where the CPU resumes after the mispredicted jump.

### The rule

`MegamorphicCallRule` finds inline cache calls: a call straight after moves of immediates
into `x9`, the register HotSpot passes the cache's data in on AArch64 (on x86-64,
`movabs rax, ...` then `call`, as `X86InlineCacheModel` describes it). With one receiver
type (and the callee kept out of line) C2 checks the class and calls the method directly,
with no `x9` setup, and a static call has none either. An inline cache call can still go
straight to one callee, which checks the receiver's class at its entry; then the call
instruction hardly ever has samples of its own, since the callee's time is the callee's.
So a call is reported when it has at least 10% of the method's samples, which only the
stub's attributed samples give it (without samples, every inline cache call is
reported). For the profile above:

```java
List<Instruction> code = new Aarch64Disassembler().decodeAll(profile.machineCode().orElseThrow(), profile.address());
List<MegamorphicCall> calls = new MegamorphicCallRule(new Aarch64InlineCacheModel()).apply(
        code, i -> profile.count((int) (i.address() - profile.address())));
MegamorphicCall call = calls.get(0);
call.call();         // bl at +0x84
call.setup();        // mov x9, #0x4fa0; movk x9, #0x2400, lsl #16; movk x9, #0xffff, lsl #32
call.loopHeader();   // +0x64, where C2 enters its rotated loop
call.samples();      // 9, the dispatch's
call.loopSamples();  // 12
```

On JDK 17, 21 and 25 the call had 70-85% of its loop's samples (11 of 13, 7 of 10, 15 of
18 in the recorded listings), and 93-98% on x86-64 under Rosetta (63 of 66, 40 of 43, 43
of 44). The loops over one and two types have no finding. The rule
reports calls outside loops too, with `loopHeader` -1: a hot megamorphic call matters
wherever the loop driving it is.

## Finding calls into the interpreter

Compiled code can call a method that has no compiled code: it hasn't been compiled yet,
it was deoptimised and not yet recompiled, it is excluded (`-XX:CompileCommand=exclude`),
or C2 won't compile it (a method over 8,000 bytes of bytecode, with the default
`-XX:+DontCompileHugeMethods`, never is). Then every call goes through a *C2I adapter*,
which moves the arguments from where compiled code passes them to where the interpreter
expects them, and the callee runs in the interpreter. A static call reaches the adapter
through a stub of its own at the end of the caller's code, which loads the callee's
`Method*` and jumps to the adapter.

```java
static int callee(int x) { return x + 1; }

static long loop(int[] values) {
    long sum = 0;
    for (int value : values) {
        sum += callee(value);
    }
    return sum;
}
```

With `loop` kept out of line, each call to `callee` costs:

| `callee` | M2, JDK 25 | x86-64 under Rosetta, JDK 17 |
|---|---|---|
| inlined | 0.58 ns/call | 0.33 |
| compiled, not inlined (`dontinline`) | 2.36 ns/call | 2.15 |
| interpreted (`exclude`) | 23.06 ns/call | 17.31 |

A profiler sees the adapter as a stub, like a vtable stub. The agent attributes its
samples to the call that reached it, as it does dispatch stubs' (see
[How it works](#how-it-works)), and also marks that call in the method's record, and the
recording keeps it, so the analysis can tell a call into the interpreter from a megamorphic
one. A method keeps one marked call per window, the last seen: with several, the next shows
up once that one is fixed. Five seconds of `loop` on an M2, JDK 25:

```
$ instructive hotspots demo.rec
  ...
  5.0 s in 1 window(s); 474 samples of CPU time: 341 compiled (71.9%), 100 interpreted, 1 stub, 32 native, 0 unknown

#1 Demo.loop([I)J
   tier 4 (C2), compile id 12: 341 samples, 71.9% of all, 100.0% of compiled
   no inferred IPC: the call at +0x60 goes into the interpreter (InterpretedCall), which the model costs as one instruction, though each call runs its stub, a C2I adapter and the interpreted callee, tens of nanoseconds, more than the rest of the code here
   InterpretedCall: call +0x60 bl 0x1170f4fe0 goes into the interpreter: 330 samples on the call and its stub +0x120-+0x13c, 97% of loop +0x54's

$ instructive profile demo.rec 1
  ...
  offset    instruction               lat  rtput    count        %
  +0x5c     ldr w1, [x10, #0x10]        4   0.50        1    0.29%
  +0x60     bl 0x1170f4fe0 <+0x120>     0   0.50       42   12.32%  (!) interpreter call
  ...
  +0x84     cmp w14, w11                2   1.00        6    1.76%
  ...
  +0x120    isb                         1   0.25        8    2.35%
  +0x124    mov x12, #0x310             1   0.25      280   82.11%

  (!) A call into the interpreter: its latency and throughput are the call instruction's, which model neither the C2I adapter (and the call's stub) it goes through nor the interpreted callee it runs, together tens of nanoseconds a call (23 ns on an M2 for a callee adding 1), where the model counts a cycle or so.
```

The `bl` at `+0x60` holds the adapter's 42 samples. It calls `+0x120`, the call's
stub, which has most of the method's samples: on AArch64 the stub starts with an `isb`,
which flushes the pipeline, so they land on the `mov` after it, which loads the
`Method*`. The 100 interpreted samples are the callee's own time, which no stack-less
profile can tie to the caller. On x86-64 the stub is `movabs rbx, <Method*>` and a `jmp`
to the adapter.

No IPC is inferred for a region whose taken path makes such a call, and `hotspots`,
`profile` and `gantt` say why instead. The model would cost the `bl` as one instruction
and give this loop 6.00 instructions a cycle, 2.5 cycles an iteration, when each
iteration takes about 23 ns, some 75 cycles: an IPC that says the loop is fast when the
call dominates it. Without an IPC there is no `LowIpc` finding either. `gantt` still
draws how the loop's instructions issue, with the reason above the chart, and a
warning icon after the call's bar (explained in its tooltip and the legend): its bar is
the `bl`'s cost, not the adapter's or the callee's. `profile` marks the call's row
`(!) interpreter call` the same way. A marked call
on a path the region doesn't take (an uncommon trap's, say) leaves the IPC alone.

### The rule

`InterpretedCallRule` takes the call the agent marked (`MethodRecord.interpreterCall()`).
If the call's direct target is inside the method, it adds that stub, from the target to
its first unconditional or indirect branch, since the stub runs only for this call. It
reports the call with the samples on it and its stub, as a share of its loop's samples
(the stub's counted in), or of the method's outside loops:

```java
List<InterpretedCall> found = new InterpretedCallRule().apply(code, method.codeBegin() + method.interpreterCall(),
        i -> method.countAt((int) (i.address() - method.codeBegin())));
InterpretedCall call = found.get(0);
call.call();         // bl at +0x60
call.stub();         // isb, mov x12/movk/movk (the Method*), mov x8/movk/movk, br x8: +0x120-+0x13c
call.loopHeader();   // +0x54
call.samples();      // 109 of the recorded listing's 116 (interpreted-call-jdk25.tsv)
```

Every marked call is reported: the mark shows calls into the interpreter happened while
sampling, and `hotspots` lists only findings covering at least 1% of a method's samples.
A virtual call whose receiver's method is interpreted is an inline cache call too, so
the dispatch and the adapter both put samples on it. When the agent marked such a call,
it is reported as an `InterpretedCall` and not as a `MegamorphicCall`. A recording
from before format 1.2 has no marks, and the rule finds nothing.

In the recorded listings the call and its stub have 84-97% of the loop's samples: 109 of
116 on an M2 with JDK 25, 129 of 133 on Linux AArch64 with JDK 17 (122 on the stub's
`mov x12`), and 37 of 44 on x86-64 with JDK 25 (28 on the `call`, 9 on the stub).

## Finding missed vectorisation

C2 vectorises a loop in its superword pass, which works on the unrolled loop: it looks
for copies of the same operations on adjacent elements and packs them into vector
instructions. It does that only if it can prove the copies independent: a store in one
copy mustn't change what a later copy loads. Two arrays of the same type might be the
same array, so when they're indexed at offsets C2 can't compare, it has to assume a
store to one may overlap a load from the other, and the copies stay scalar. The loop is
unrolled, so [Finding loops that aren't unrolled](#finding-loops-that-arent-unrolled)
has nothing to say about it, but each iteration does one element's work per copy where
a vector instruction would do two or more.

### DAXPY, with and without offsets

```java
static void daxpy(double a, double[] x, double[] y) {
    for (int i = 0; i < y.length; i++) {
        y[i] += a * x[i];
    }
}

static void daxpyWithOffsets(double a, double[] x, int xOffset, double[] y, int yOffset, int n) {
    for (int i = 0; i < n; i++) {
        y[yOffset + i] += a * x[xOffset + i];
    }
}
```

On 4,096-element arrays, with `daxpyWithOffsets` called with offsets 1 and 0, on an
Apple M2 (best of 20 rounds):

| | JDK 17 (Linux) | JDK 21 (Linux) | JDK 25 (Linux) | JDK 25 (macOS) |
|---|---|---|---|---|
| `daxpy` | 0.136 ns/element | 0.123 | 0.128 | 0.119 |
| `daxpyWithOffsets(a, x, 1, y, 0, n)` | 0.282 ns/element | 0.301 | 0.314 | 0.297 |
| `daxpyWithOffsets(a, x, 0, y, 0, n)` | 0.271 ns/element | 0.300 | 0.312 | 0.296 |
| `y[i] += a * x[i + 1]` | 0.249 ns/element | 0.242 | 0.132 | 0.123 |

Offsets of 0 don't help: C2 compiles the method once for any offsets, so the
code can't depend on their values. A constant offset is different: C2 can compare
`x[i + 1]` with `y[i]`, and JDK 25 vectorises that loop. JDK 17 and 21 don't, because
their superword pass also needs the loads aligned with the stores.

`daxpy` loads and stores two doubles at a time (`ldr q`, `str q`). `daxpyWithOffsets` is
unrolled four times, and each copy loads `x` and `y`, multiplies, adds and stores one
double. Its main loop on JDK 25 (Linux):

```
MissedVectorisationTest.daxpyWithOffsets(D[DI[DII)V
  tier 4 (C2), compile id 1689, 544 bytes at 0x0000ffff93fb01c0, 99 samples

  pc                  bytes        instruction                     count        %
  ...
  0x0000ffff93fb02a0  4f 7d 40 93  sxtw x15, w10
  0x0000ffff93fb02a4  30 02 0f 8b  add x16, x17, x15
  0x0000ffff93fb02a8  30 6c 30 8b  add x16, x1, x16, uxtx #3
  0x0000ffff93fb02ac  10 0a 40 fd  ldr d16, [x16, #0x10]
  0x0000ffff93fb02b0  cf 01 0f 8b  add x15, x14, x15
  0x0000ffff93fb02b4  6f 6c 2f 8b  add x15, x3, x15, uxtx #3
  0x0000ffff93fb02b8  f1 09 40 fd  ldr d17, [x15, #0x10]
  0x0000ffff93fb02bc  10 0a 60 1e  fmul d16, d16, d0
  0x0000ffff93fb02c0  10 2a 71 1e  fadd d16, d16, d17
  0x0000ffff93fb02c4  f0 09 00 fd  str d16, [x15, #0x10]
  0x0000ffff93fb02c8  10 0e 40 fd  ldr d16, [x16, #0x18]
  0x0000ffff93fb02cc  f1 0d 40 fd  ldr d17, [x15, #0x18]
  0x0000ffff93fb02d0  10 0a 60 1e  fmul d16, d16, d0
  0x0000ffff93fb02d4  10 2a 71 1e  fadd d16, d16, d17
  0x0000ffff93fb02d8  f0 0d 00 fd  str d16, [x15, #0x18]
  0x0000ffff93fb02dc  10 12 40 fd  ldr d16, [x16, #0x20]              20   20.20%
  0x0000ffff93fb02e0  f1 11 40 fd  ldr d17, [x15, #0x20]               8    8.08%
  0x0000ffff93fb02e4  10 0a 60 1e  fmul d16, d16, d0
  0x0000ffff93fb02e8  10 2a 71 1e  fadd d16, d16, d17
  0x0000ffff93fb02ec  f0 11 00 fd  str d16, [x15, #0x20]               1    1.01%
  0x0000ffff93fb02f0  50 00 0a 0b  add w16, w2, w10
  0x0000ffff93fb02f4  2f cc 30 8b  add x15, x1, w16, sxtw #3
  0x0000ffff93fb02f8  f0 15 40 fd  ldr d16, [x15, #0x28]              14   14.14%
  0x0000ffff93fb02fc  8f 00 0a 0b  add w15, w4, w10
  0x0000ffff93fb0300  6f cc 2f 8b  add x15, x3, w15, sxtw #3           2    2.02%
  0x0000ffff93fb0304  f1 15 40 fd  ldr d17, [x15, #0x28]               1    1.01%
  0x0000ffff93fb0308  10 0a 60 1e  fmul d16, d16, d0
  0x0000ffff93fb030c  4a 11 00 11  add w10, w10, #0x4
  0x0000ffff93fb0310  10 2a 71 1e  fadd d16, d16, d17
  0x0000ffff93fb0314  f0 15 00 fd  str d16, [x15, #0x28]              53   53.54%
  0x0000ffff93fb0318  5f 01 0c 6b  cmp w10, w12
  0x0000ffff93fb031c  2b fc ff 54  b.lt 0xffff93fb02a0 <+0xe0>
  ...
```

Four copies of `ldr d`, `ldr d`, `fmul`, `fadd`, `str d`, each 8 bytes further on
(`#0x10`, `#0x18`, `#0x20`, `#0x28`), with `a` in `d0` shared by all of them. The last
copy computes its addresses again from the offsets (`w2`, `w4`), but still at the next
element. Each copy loads after the copy before it stored. If `x` and `y` were one array
with `xOffset = yOffset - 1`, copy 2's load of `x` would read the element copy 1 had just
stored, making the loop `y[j] += a * y[j - 1]`, a recurrence. That is the dependence C2
can't rule out.

### On x86

The same method on x86-64, JDK 25 (Linux, SSE4.2: recorded under Rosetta, which has no
AVX), is also unrolled four times and kept scalar. x86 folds each load into the
arithmetic, and SSE's two-operand forms overwrite their destination, so every copy first
copies `a` from `xmm0`:

```
  bytes                     count  offset  instruction
  66 0f 28 d8                   0  +0x104  movapd xmm3, xmm0
  66 49 0f 7e d3                0  +0x108  movq r11, xmm2
  f2 43 0f 59 5c f3 10          5  +0x10d  mulsd xmm3, qword ptr [r11 + 8*r14 + 0x10]
  f2 0f 58 5c f1 10             5  +0x114  addsd xmm3, qword ptr [rcx + 8*rsi + 0x10]
  f2 0f 11 5c f1 10             1  +0x11a  movsd qword ptr [rcx + 8*rsi + 0x10], xmm3
  66 0f 28 d8                   0  +0x120  movapd xmm3, xmm0
  f2 43 0f 59 5c f3 18          3  +0x124  mulsd xmm3, qword ptr [r11 + 8*r14 + 0x18]
  f2 0f 58 5c f1 18             8  +0x12b  addsd xmm3, qword ptr [rcx + 8*rsi + 0x18]
  f2 0f 11 5c f1 18             9  +0x131  movsd qword ptr [rcx + 8*rsi + 0x18], xmm3
  66 0f 28 d8                   0  +0x137  movapd xmm3, xmm0
  f2 43 0f 59 5c f3 20          6  +0x13b  mulsd xmm3, qword ptr [r11 + 8*r14 + 0x20]
  f2 0f 58 5c f1 20             9  +0x142  addsd xmm3, qword ptr [rcx + 8*rsi + 0x20]
  f2 0f 11 5c f1 20             4  +0x148  movsd qword ptr [rcx + 8*rsi + 0x20], xmm3
  66 0f 28 d8                   0  +0x14e  movapd xmm3, xmm0
  f2 43 0f 59 5c eb 28          9  +0x152  mulsd xmm3, qword ptr [r11 + 8*r13 + 0x28]
  f2 42 0f 58 5c c9 28          6  +0x159  addsd xmm3, qword ptr [rcx + 8*r9 + 0x28]
  f2 42 0f 11 5c c9 28         27  +0x160  movsd qword ptr [rcx + 8*r9 + 0x28], xmm3
  41 83 c2 04                   2  +0x167  add r10d, 0x4
  44 3b d0                      1  +0x16b  cmp r10d, eax
  0f 8c 6f ff ff ff             0  +0x16e  jl <+0xe3>
```

`movq r11, xmm2` reloads `x`'s address, which C2 has spilled to a vector register. Like
`movapd xmm3, xmm0`, it moves a scalar, so neither makes the loop count as vectorised:
on x86 that takes a `ymm` or `zmm` register, a whole vector in memory (`xmmword ptr`...)
or a packed operation. With AVX, the copies use three-operand forms instead
(`vmulsd xmm3, xmm0, qword ptr [...]`), with no copy of `a`. An `int` kernel is compiled
to read-modify-writes of memory, `add dword ptr [rcx + 4*rdi + 0x10], edx`, each a load,
an add and a store in one instruction.

### The rule

`MissedVectorisationRule` looks for the copies a superword pass would pack, starting from
the stores, as superword does. In each innermost loop with at least 10% of the method's
samples and no vector instructions, it follows each plain store's data register back
through the iteration to the expression computing it, made of loads (on x86, also the
memory operands folded into arithmetic), values from outside the loop (`d0`, `xmm0`), and
operations with vector equivalents: floating-point arithmetic, fused multiply-adds and
conversions, integer add, subtract, logic, shifts and extensions, and 32-bit multiplies
(Advanced SIMD has no 64-bit multiply, and x86 only has one with AVX-512). An x86
read-modify-write of memory is a store of its result. Stores whose expressions match,
operation by operation and immediate by immediate, are copies if:

- they store adjacent elements, and the loads in each position of their expressions load
  adjacent elements: their immediate offsets step by the element's size;
- they share no instructions, and none uses a value another computed, in the same
  iteration or the one before;
- each loads something.

So it doesn't report a recurrence such as `y[i] = a * y[i - 1] + x[i]`, which C2 also
unrolls (eight times on JDK 25) but whose copies each take the previous copy's result in a
register; a floating-point sum, which stores nothing and which C2 can't vectorise without
changing its rounding; or a `long` multiply.

What is an operation, a load, a store or a vector instruction differs by architecture, so
the rule takes a `VectorisationModel`: `Aarch64VectorisationModel` or
`X86VectorisationModel`, or `VectorisationModel.forArchitecture(System.getProperty("os.arch"))`.
For the AArch64 profile above:

```java
List<Instruction> code = new Aarch64Disassembler().decodeAll(profile.machineCode().orElseThrow(), profile.address());
List<MissedVectorisation> findings = new MissedVectorisationRule(new Aarch64VectorisationModel()).apply(
        code, new Aarch64RegisterModel(), i -> profile.count((int) (i.address() - profile.address())));
MissedVectorisation found = findings.get(0);
found.header();       // +0xe0
found.lanes();        // 4: the copies
found.elementSize();  // 8
found.copies();       // each copy's ldr, ldr, fmul, fadd, str, the stores at +0x104, +0x118, +0x12c, +0x154
found.operations();   // fmul d16, d16, d0; fadd d16, d16, d17
found.samples();      // 99, all of the method's
```

On x86 (`new MissedVectorisationRule(new X86VectorisationModel())` with an
`X86Disassembler` and `X86RegisterModel`), the listing above gives the loop at `+0xe3`,
4 lanes of 8 bytes, each copy `movapd`, `mulsd`, `addsd`, `movsd`.

The fix is usually to give C2 code it can compare: index both arrays from zero (copy a
slice, or pass the arrays without offsets where the offsets are always zero), or write
the kernel with the Vector API.

## Finding missed vectorisation in reductions

A reduction combines a loop's elements into one value: a sum, a product, a bitwise and,
or or exclusive or. Each step needs the result of the step before, so a scalar loop runs
at the latency of its operation, one element per add however wide the core is. Integer
addition is associative and commutative, so the elements could be added in vector lanes,
four or more at a time, and the lanes added together once after the loop. C2 unrolls such
a loop, but often leaves it scalar: the unrolled copies still add into one register, one
after another. `MissedVectorisationRule` can't see this, because it starts from stores,
and a reduction stores nothing until the loop ends.

### Summing a string's chars

```java
public int testString() {
    String sequence = this.string;
    int sum = 0;
    for (int i = 0, j = sequence.length(); i < j; ++i) {
        sum += sequence.charAt(i);
    }
    return sum;
}
```

Over 65,536 Latin-1 chars, C2 on JDK 25 (Linux, AArch64) unrolls the loop 16 times: 16
byte loads (`ldrb`) of adjacent chars, and 16 adds, each into the result of the one
before:

```
  bytes          count  offset  instruction
  22 c2 30 8b           +0x0c0  add x2, x17, w16, sxtw
  4a 40 40 39           +0x0c4  ldrb w10, [x2, #0x10]
  4c 44 40 39           +0x0c8  ldrb w12, [x2, #0x11]
  0a 00 0a 0b           +0x0cc  add w10, w0, w10
  4d 48 40 39        1  +0x0d0  ldrb w13, [x2, #0x12]
  4a 01 0c 0b           +0x0d4  add w10, w10, w12
  4c 4c 40 39           +0x0d8  ldrb w12, [x2, #0x13]
  4a 01 0d 0b           +0x0dc  add w10, w10, w13
  ...
  4c 5c 40 39        6  +0x0f8  ldrb w12, [x2, #0x17]
  4b 01 0d 0b           +0x0fc  add w11, w10, w13
  ...
  4a 78 40 39        1  +0x130  ldrb w10, [x2, #0x1e]
  ad 01 0b 0b           +0x134  add w13, w13, w11
  4c 7c 40 39       91  +0x138  ldrb w12, [x2, #0x1f]
  aa 01 0a 0b           +0x13c  add w10, w13, w10
  10 42 00 11           +0x140  add w16, w16, #0x10
  40 01 0c 0b           +0x144  add w0, w10, w12
  1f 02 03 6b           +0x148  cmp w16, w3
  ab fb ff 54           +0x14c  b.lt <+0xc0>
```

The sum is carried in `w0` from one iteration to the next, through 16 dependent adds;
the loads don't depend on each other. 91 of the method's 99 samples land on the last
load, where the core waits for the chain (`LongDependencyChainRule` reports it as a
recurrence). On x86-64 (JDK 25, Linux) the loop is the same, with `movzx` loads and
`add eax, ...`, but C2 runs out of registers and spills three of the loaded bytes to the
stack, adding them from there (`add eax, dword ptr [rsp + 0x8]`).

This shape depends on what else the JVM has done. `String.charAt` tests whether the
string is Latin-1 or UTF-16, and C2 compiles that test from a profile shared by every
caller. If the UTF-16 branch has been taken, even rarely, C2 keeps it as a call to
`StringUTF16.charAt` ("low call site frequency"), and a call in the loop stops it being
unrolled at all: then [`NotUnrolledLoopRule`](#finding-loops-that-arent-unrolled) reports
it instead. `StringBuilder.charAt` reads a UTF-16 char with an intrinsic from JDK 21, so
there the loop stays free of calls: C2 tests the coder once before the loop and unrolls
a copy for each, both reductions.

How much a vector reduction gains, measured on an Apple M2 with JDK 25 (65,536 elements,
best of 30 rounds): summing an `int[]` the way C2 does, 0.305 ns/element; with the Vector
API (`IntVector.SPECIES_PREFERRED`, 4 lanes, one vector accumulator reduced after the
loop), 0.150. Splitting the scalar sum into 4 accumulators by hand gained less, 0.274
(and 2 accumulators were slower, 0.482, for the string): the gain comes from vector lanes,
not from shorter chains alone.

### The rule

`MissedReductionVectorisationRule` starts from the values carried round a loop
(`DependencyGraph.recurrences()`) instead of from stores. In each innermost loop with at
least 10% of the method's samples and no vector instructions, a recurrence is a reduction
when its cycle through one iteration is a chain of one associative, commutative integer
operation (`add`, `and`, `orr`/`or`, `eor`/`xor`, 32-bit `mul`/`imul`), at least two of
them, with only register moves between them, each combining the accumulator so far with
one other operand. Each of those operands is an element, and its expression is built as
`MissedVectorisationRule` builds a stored value's, down to loads, through moves and
through spills to the stack and the reloads of them. The elements are lanes of one
vector reduction when:

- their expressions have the same shape, immediates included, and each loads something;
- they load adjacent elements: sorted by address, each load is the element after the
  same load of the lane before (an AArch64 `ldp` loads two lanes' elements at once);
- they share no instructions and don't use each other's values;
- the chain is the accumulator's only path: each step's accumulator comes only from the
  step before. A sum on one branch of an `if` or a `switch` may skip steps, and a prefix
  sum, whose partial sums are stored, is a scan.

So it doesn't report a floating-point sum, which C2 keeps in order because reordering
changes its rounding; a hash such as `h = 31 * h + a[i]`, whose steps are a multiply and
an add; a loop that wasn't unrolled, whose chain has one step; or a 64-bit product, which
has no vector multiply on Advanced SIMD (or on x86 without AVX-512).

It takes the same `VectorisationModel` as `MissedVectorisationRule`. For the profile
above:

```java
List<MissedReductionVectorisation> findings = new MissedReductionVectorisationRule(new Aarch64VectorisationModel())
        .apply(code, new Aarch64RegisterModel(), i -> profile.count((int) (i.address() - profile.address())));
MissedReductionVectorisation found = findings.get(0);
found.operation();          // "add w"
found.carriedRegister();    // "x0"
found.lanes();              // 16
found.elementSize();        // 1
found.reductions();         // the 16 adds, in the order of the chain
found.elements();           // each lane's ldrb, in the order of the chars
found.elementOperations();  // empty: the chars are added as loaded
found.samples();            // 99, all of the method's
```

On x86 the same loop gives `add d`, carried in `rax`, 16 lanes of 1 byte, three of them
each a `movzx` and its spill (the `add` reading the stack slot is the chain's). Where the elements are loaded by the adds
themselves (`add eax, dword ptr [rsi + 4*rcx + 0x10]`, as C2 sums an `int[]` on x86),
each lane's `elements()` list is empty.

The fix is to vectorise the reduction by hand where it is hot: with the Vector API,
accumulate a vector of lanes and reduce it once after the loop (`reduceLanes`).

## Finding atomics in hot loops

`AtomicLong`, `AtomicInteger`, `AtomicBoolean`, `LongAdder` and volatile fields compile
to atomic read-modify-writes, fences, and acquire loads and release stores. Each atomic
read-modify-write has to own its cache line and, in the orderings Java gives it, keeps
later accesses from starting until it completes, so the CPU can't overlap one iteration's
update with the next. On one thread, with no contention, the measurements below put that
at several times an ordinary add; across threads, each update also moves the cache line
between cores. Volatile reads and writes (`get()`, `set()`) cost less, but still constrain
reordering on AArch64.

### Updating an AtomicLong per element

```java
static long addAndGet(AtomicLong counter, int[] data) {
    long sum = 0;
    for (int i = 0; i < data.length; i++) {
        sum += counter.addAndGet(data[i]);
    }
    return sum;
}
```

On 4,096-element arrays, uncontended, one thread, JDK 25 on an Apple M2 (best of 10 rounds):

| loop body | macOS | Linux (Docker) | what C2 emits per element (AArch64; x86) |
|---|---|---|---|
| `box[0] += data[i]` | 0.58 ns/element | 0.85 | loads and adds: C2 keeps `box[0]` in a register |
| `sum += data[i]`, then `counter.addAndGet(sum)` once | 0.56 | 0.78 | nothing atomic in the loop |
| `counter.addAndGet(data[i])` | 3.75 | 3.78 | `ldaddal`; `lock xadd` |
| `counter.incrementAndGet()`, result unused | 1.87 | 1.97 | `ldaddal` into `xzr`; `lock add` |
| `AtomicInteger.getAndAdd(data[i])` | 3.76 | 4.38 | `ldaddal`; `lock xadd` |
| `AtomicBoolean.compareAndSet(...)` | 3.72 | 7.73 | `casal`; `lock cmpxchg` |
| `LongAdder.add(data[i])` | 4.87 | 8.75 | `ldar`, `ldar`, `dmb ish`, `casl`; `lock cmpxchg` |
| `AtomicInteger.get() ^ data[i]` | 0.31 | 0.32 | `ldar`; a plain `mov` |
| `AtomicBoolean.set(...)` | 0.29 | 0.60 | `stlr`; a plain `mov`, and a fence per unrolled iteration |

An uncontended `LongAdder` is no cheaper than an `AtomicLong`: until it sees contention it
CASes its base, after reading its `cells` and `base` fields. Its cells only help when
threads collide.

The loop on JDK 25 (Linux, AArch64) is unrolled four times, with an `ldaddal` (an atomic
add, with acquire and release semantics) per element. The samples land mostly on the
instruction after each `ldaddal`, where the CPU waits for it:

```
  bytes                     count  offset  instruction
  50 c8 2d 8b                   1  +0x090  add x16, x2, w13, sxtw #2
  11 12 80 b9                   1  +0x094  ldrsw x17, [x16, #0x10]
  72 02 f1 f8                   6  +0x098  ldaddal x17, x18, [x19]
  01 16 80 b9                  14  +0x09c  ldrsw x1, [x16, #0x14]
  83 02 e1 f8                   5  +0x0a0  ldaddal x1, x3, [x20]
  04 1a 80 b9                  11  +0x0a4  ldrsw x4, [x16, #0x18]
  a5 02 e4 f8                   6  +0x0a8  ldaddal x4, x5, [x21]
  10 1e 80 b9                  12  +0x0ac  ldrsw x16, [x16, #0x1c]
  e6 00 f0 f8                   0  +0x0b0  ldaddal x16, x6, [x7]
  51 02 11 8b                  18  +0x0b4  add x17, x18, x17
  ...
  ad 11 00 11                   2  +0x0d0  add w13, w13, #0x4
  00 02 11 8b                   1  +0x0d4  add x0, x16, x17
  bf 01 0f 6b                   0  +0x0d8  cmp w13, w15
  ab fd ff 54                   0  +0x0dc  b.lt <+0x90>
```

On x86 it is a `lock xadd` per element, and the samples land the same way:

```
  bytes                     count  offset  instruction
  4a 63 6c 82 10                0  +0x090  movsxd rbp, dword ptr [rdx + 4*r8 + 0x10]
  48 8b dd                      0  +0x095  mov rbx, rbp
  f0 48 0f c1 5e 10             0  +0x098  lock xadd qword ptr [rsi + 0x10], rbx
  4e 63 74 82 14               13  +0x09e  movsxd r14, dword ptr [rdx + 4*r8 + 0x14]
  49 8b fe                      0  +0x0a3  mov rdi, r14
  f0 48 0f c1 7e 10             4  +0x0a6  lock xadd qword ptr [rsi + 0x10], rdi
  4e 63 6c 82 18               24  +0x0ac  movsxd r13, dword ptr [rdx + 4*r8 + 0x18]
  ...
```

Without LSE (`-XX:-UseLSE`, or a CPU without it), each update is instead a small loop of
its own: `ldaxr`, `add`, `stlxr`, and `cbnz` back to the `ldaxr` if another core got in
between.

### The rule

`FetchInLoopRule` takes a `MemoryOrderingModel` (`Aarch64MemoryOrderingModel`,
`X86MemoryOrderingModel`, or `MemoryOrderingModel.forArchitecture(os.arch)`), which
classifies instructions as:

| | AArch64 | x86-64 |
|---|---|---|
| acquire loads | `ldar`, `ldapr` and their forms | none: volatile reads are plain `mov`s |
| release stores | `stlr` and its forms | none: volatile writes are plain `mov`s |
| atomic updates | LSE atomics in every ordering (`ldaddal`, `casal`, `casl`, `swpal`, `ldsetal`...), load/store-exclusives | `lock`-prefixed instructions, `xchg` with memory |
| fences | `dmb` (`ish`, `ishld`, `ishst`) | `mfence`, a locked add or or of 0 to the stack (`lock add dword ptr [rsp - 0x40], 0x0`) |

Each such instruction belongs to the smallest loop containing it, skipping the retry loop
of a load/store-exclusive pair. A loop is reported if it has at least 10% of the method's
samples (or always, without samples). The finding lists the accesses with their kind and
samples, counting the instruction after each one too, since that's where a stalled
access's samples land, or after an atomic update, whose result the next instructions
wait for, the three after it in its block (on a GitHub Actions arm64 runner a `casal`'s
samples land two instructions later, on the `cset` after its `cmp`). For the AArch64 profile above:

```java
List<Instruction> code = new Aarch64Disassembler().decodeAll(profile.machineCode().orElseThrow(), profile.address());
List<FetchInLoop> findings = new FetchInLoopRule(new Aarch64MemoryOrderingModel())
        .apply(code, i -> profile.count((int) (i.address() - profile.address())));
FetchInLoop loop = findings.get(0);
loop.header();                                // +0x90
loop.accesses();                              // the four ldaddal, each ATOMIC_UPDATE
loop.accesses(Ordering.ATOMIC_UPDATE).size(); // 4
loop.samples();                               // 82, all of the method's
loop.accessSamples();                         // 72, on the ldaddal and the instructions after them
```

Findings are ranked by `accessSamples`. Uncontended, acquire loads and release stores
have few of their loop's samples (`AtomicInteger.get()`: 45 of 97; `AtomicBoolean.set`:
21 of 95) and atomic updates most of them (`AtomicLong.incrementAndGet()`: 99 of 99),
so a loop with an atomic update ranks above one that only reads a volatile field. An
atomic updated once after the loop isn't reported.

What the rule reports is where these instructions execute and how many samples they and
the instructions after them have. It can't tell whether the program needs them on every
iteration, and timer samples can't tell an uncontended update from one whose cache line is
moving between cores. A stack profile that resolves inlined frames also shows calls such
as `AtomicLong.addAndGet` as hot; volatile field accesses and barriers the compiler
inserts have no frame of their own, and show up here only.

## Finding allocation in hot loops

C2 allocates small objects inline, from the thread's TLAB (thread-local allocation
buffer): it loads the TLAB's top from the current thread, adds the object's size, checks
the result against the TLAB's end, stores it back as the new top, and initialises the
object's header, class and fields. Autoboxing an `int` outside `Integer`'s cache
(-128 to 127), and creating an object or array per element, compiles to this when escape
analysis can't remove the object. The garbage collector's share of the cost runs
elsewhere, mostly in its own threads, so a profile of the loop doesn't show it.

### Boxing into an array

```java
static long boxIntegers(int[] data, Integer[] out) {
    for (int i = 0; i < data.length; i++) {
        out[i] = data[i];        // Integer.valueOf: a new Integer for values outside the cache
    }
    return out[out.length - 1];
}
```

On 4,096 elements from 1,000 up, one thread, on an Apple M2 (best of 10 rounds; Linux in
Docker):

| loop body | JDK 17 (Linux) | JDK 21 (Linux) | JDK 25 (Linux) | JDK 25 (macOS) |
|---|---|---|---|---|
| `out[i] = data[i]` into an `int[]` | 0.052 ns/element | 0.050 | 0.049 | 0.051 |
| `out[i] = data[i]` into an `Integer[]` | 3.72 | 3.79 | 3.69 | 1.50 |
| `out[i] = data[i] & 127` into an `Integer[]`: every box cached | 1.11 | 1.08 | 1.19 | 1.18 |
| `out[i] = data[i]` into a `Long[]` | 3.98 | 3.93 | 3.97 | 1.80 |
| `list.add(data[i])` on an `ArrayList<Integer>` | 4.83 | 4.78 | 5.14 | 2.91 |
| `out[i] = new int[] {data[i], i}` | 4.38 | 4.39 | 4.19 | 2.12 |
| `Integer sum = 0; sum += data[i]` | 3.27 | 3.15 | 0.39 | 0.44 |

On Linux the cached boxes cost a third of the allocated ones; what remains is storing a
reference into the array, with G1's write barrier. The boxed sum is the clearest difference between
JDKs: on 17 and 21 every partial sum is a new `Integer`, two per iteration of the loop
unrolled twice; JDK 25's escape analysis removes them, and the loop doesn't allocate.

The `Integer[]` loop on JDK 25 (Linux, AArch64). C2 has rotated it: the TLAB check for the
next element ends the iteration (`+0x124`-`+0x134`), and the iteration starts by storing
the new top (`str x12, [x28, #0x1c8]`; `x28` is the thread) and initialising the box:

```
  bytes                     count  offset  instruction
  8c e7 00 f9                   0  +0x094  str x12, [x28, #0x1c8]
  4d 03 a0 d2                   0  +0x098  mov x13, #0x1a0000
  0d a5 9b f2                   0  +0x09c  movk x13, #0xdd28
  0b 00 00 f9                   0  +0x0a0  str x11, [x0]
  0d 08 00 b9                   0  +0x0a4  str w13, [x0, #0x8]
  90 61 80 f9                   0  +0x0a8  prfm pstl1keep, [x12, #0xc0]
  1f 0c 00 b9                   2  +0x0ac  str wzr, [x0, #0xc]
  1d 0c 00 b9                   4  +0x0b0  str w29, [x0, #0xc]
  bf 3a 03 d5                   0  +0x0b4  dmb ishst
  eb 03 00 aa                  12  +0x0b8  mov x11, x0
  ...
  90 23 41 39                  41  +0x0c8  ldrb w16, [x28, #0x48]
  50 0c 00 35                   0  +0x0cc  cbnz w16, <G1 pre-barrier>
  8b 01 00 b9                   2  +0x0d0  str w11, [x12]
  ...
  0d 02 40 39                  12  +0x0f8  ldrb w13, [x16]
  ...
  7d 11 40 b9                   7  +0x114  ldr w29, [x11, #0x10]
  ac 03 02 11                   0  +0x118  add w12, w29, #0x80
  9f 01 04 71                   0  +0x11c  cmp w12, #0x100
  c3 02 00 54                   0  +0x120  b.lo <the cache>
  80 e7 40 f9                   0  +0x124  ldr x0, [x28, #0x1c8]
  8b ef 40 f9                   3  +0x128  ldr x11, [x28, #0x1d8]
  0c 40 00 91                   0  +0x12c  add x12, x0, #0x10
  9f 01 0b eb                   1  +0x130  cmp x12, x11
  e3 fa ff 54                   0  +0x134  b.lo <+0x90>
```

The box is 16 bytes (`add x12, x0, #0x10`): the mark word (`str x11, [x0]`), the compressed
class pointer (`str w13, [x0, #0x8]`), and the `int`, zeroed and then stored. The
`dmb ishst` after it is the barrier that makes the object's fields visible before the
reference to it. Most of the loop's samples aren't on the allocation but on storing the
reference with G1's barriers (`ldrb w16, [x28, #0x48]`, whether marking is active; the
card table load at `+0x0f8`). On x86 the same sequence is `mov rax, qword ptr [r15 + 0x1c8]`,
`mov r10, rax`, `add r10, 0x10`, `cmp r10, qword ptr [r15 + 0x1d8]`, `jb`, and
`mov qword ptr [r15 + 0x1c8], r10`; JDK 17 and 21 keep the TLAB at other offsets in the
thread.

### The rule

`AllocationInLoopRule` takes an `AllocationModel` (`Aarch64AllocationModel`,
`X86AllocationModel`, or `AllocationModel.forArchitecture(os.arch)`), which recognises
loads and stores of fields of the thread register (`x28`, `r15`), adds of a size
(`add`, `lea`, of a constant or of a register for an array whose length is computed),
register moves and compares. An allocation is a store to a thread field whose value is an
add to a load of the same field, through any moves, and which is compared with another
thread field. Offsets aren't assumed, since they differ between JDKs, and the compare
leaves out other thread-local counters that are loaded, changed and stored back, such as
the index of G1's barrier queues. Values are traced across the loop's back edge too,
since the store of the new top can start the iteration. The stores addressed by the new
object are its initialisation.

Each allocation belongs to the smallest natural loop containing it, or, if none does, to
the cycle in the control flow graph containing it, for loops C2 enters at more than one
place. (Calls into uncommon traps never return, so they end their paths: on x86 the
`list.add` loop on JDK 25 is entered in its middle and, when the trap's call fell through,
was also reached through it, so it wasn't a natural loop.) A loop
is reported if it has at least 10% of the method's samples (or always, without samples).
For the profile above:

```java
List<Instruction> code = new Aarch64Disassembler().decodeAll(profile.machineCode().orElseThrow(), profile.address());
List<AllocationInLoop> findings = new AllocationInLoopRule(new Aarch64AllocationModel())
        .apply(code, new Aarch64RegisterModel(), i -> profile.count((int) (i.address() - profile.address())));
AllocationInLoop loop = findings.get(0);
loop.header();                                   // +0x10c, where the loop is entered
AllocationInLoop.Allocation box = loop.allocations().get(0);
box.size();                                      // 16
box.store();                                     // str x12, [x28, #0x1c8]
box.fastPath();                                  // the str, ldr x0, ldr x11, add, cmp
box.initialisation();                            // str x11, [x0]; str w13, [x0, #0x8]; str wzr, [x0, #0xc]; str w29, [x0, #0xc]
loop.samples();                                  // 95, all of the method's
loop.allocationSamples();                        // 10, on the allocation and the instructions after it
```

Whether a loop allocates can't always be read from the source, or even from the JDK
version. `map.get(key)` on a `HashMap<Integer, String>`, with an `int` key from a random
number generator, boxes the key for the lookup. Where C2 inlines the whole lookup, it
removes the box and the loop doesn't allocate. Where the box is compared by reference with
the node's key and passed to a call C2 doesn't inline, it is allocated, 16 bytes per lookup
(24 of 78 samples on JDK 25, macOS). JDK 17 removed the box in every run so far, and JDK 21
and 25 mostly allocated it, but the same Alpine OpenJDK 21 build allocated it on an Apple M2
and removed it on a GitHub Actions arm64 runner. Measured with
`ThreadMXBean.getCurrentThreadAllocatedBytes()`, the rule's findings matched what the
thread allocated in every case. The tests check both directions: with escape analysis on,
a loop the rule reports no allocation in has to show none in
`ThreadMXBean.getCurrentThreadAllocatedBytes()`, and one it reports has to show the
object's size per element; with escape analysis off (`-XX:-DoEscapeAnalysis`), this loop
and the boxed sum always allocate, and have to be found.

An allocation on a path the loop rarely takes, such as growing an `ArrayList`'s array, is
reported too, with its own samples (none, in the `list.add` loop). The class allocated
isn't named: the code has its class pointer as an immediate, which only the JVM can
resolve.

## Finding card-marking store barriers

The Serial and Parallel collectors track references from old objects to young ones with a
card table: a byte per 512 bytes of heap. After every reference store, C2 marks the card of
the address stored to as dirty. It shifts the address right by 9, adds the table's base, and
stores a zero byte there:

```
  str w13, [x5]                     ; the reference store (a compressed oop)
  lsr x13, x5, #9                   ; the card's index
  strb wzr, [x19, x13, lsl #0]      ; dirty it: x19 holds the card table's base
```

On x86 it is `shr r8, 0x9` and `mov byte ptr [r14 + r8], r12b` (`r12` is the compressed
oop base, zero here). The barrier is a second store per reference store, and the card table
is shared: one 64- or 128-byte cache line of it covers the cards of 32 or 64 KiB of heap. So
threads storing into objects within those few kilobytes of each other write the same line
of the card table, even though their objects are on different lines, and the line can move
between their cores. How much that costs depends on the machine, as below. With `-XX:+UseCondCardMark` C2 loads the card first and skips the store
if it is already dirty, which costs a load and a branch per store instead. G1, ZGC and
Shenandoah have barriers of their own, which this doesn't cover.

### Two threads storing near each other

Each thread stores references into its own 8-element slice of one `Object[]`, the slices
1 KiB or 128 KiB apart: on different heap cache lines either way, with their cards on the
same line of the card table at 1 KiB:

```java
static long store(Object[] array, int offset, Object[] values, int n) {
    for (int i = 0; i < n; i++) {
        array[offset + (i & 7)] = values[i & 15];
    }
    return array.length;
}
```

With the Parallel collector:

| | JDK 17, Docker on an M2 | JDK 21, Docker on an M2 | JDK 25, Docker on an M2 | JDK 25, x86-64 under Rosetta in Docker | JDK 25, macOS on an M2 | GitHub Actions runners |
|---|---|---|---|---|---|---|
| two threads, slices 1 KiB apart | 5.29 ns/store | 4.99 | 4.93 | 7.77 | 0.94 | 0.89 |
| two threads, slices 128 KiB apart | 1.40 | 1.41 | 1.39 | 2.71 | 0.90 | 0.89 |
| two threads 1 KiB apart, `-XX:+UseCondCardMark` (Serial) | 0.96 | 0.96 | 0.98 | 2.26 | 0.97 | |

How much sharing a line of the card table costs depends heavily on the machine. Linux in
Docker on an M2 made each store 3.5 times slower, and checking the card first removed the
difference; macOS on the same cores barely showed it with two threads (four took 1.32 ns a
store against 0.89 apart, eight 2.25 against 1.26), and GitHub Actions runners, x86-64 and
arm64, not at all with two. The Docker result is likely an effect of the virtual machine,
not of the card table alone. Storing `int`s instead, which needs no barrier, took 0.71 ns
in Docker.

Where the sharing was expensive, the samples didn't show where the time went. With one
thread, or with the cards apart, the two card stores of the loop (unrolled twice) had about
20% of the loop's samples in Docker on the M2. With four threads sharing the line, the store
took 11 ns, and the card stores had 3%:

```
  bytes                     count  offset  instruction
  11 0a 00 12                  83  +0x0c0  and w17, w16, #0x7
  ff 01 0a 6b                 232  +0x0c8  cmp w15, w10
  ...
  ad 11 40 b9                 334  +0x0dc  ldr w13, [x13, #0x10]
  ...
  ad 00 00 b9                   1  +0x0f4  str w13, [x5]
  ad fc 49 d3                   0  +0x0f8  lsr x13, x5, #9
  ...
  7f 7a 2d 38                  28  +0x104  strb wzr, [x19, x13, lsl #0]
  ...
  0f fc 49 d3                   7  +0x11c  lsr x15, x0, #9
  ce 09 00 11                   0  +0x120  add w14, w14, #0x2
  7f 7a 2f 38                   0  +0x124  strb wzr, [x19, x15, lsl #0]
  0d 00 00 b9                  24  +0x128  str w13, [x0]
  ...
  eb fb ff 54                   0  +0x134  b.lt <+0xb0>
```

The card stores wait in the store buffer for the line, and the stall is sampled at the top
of the next iteration, on the load of the next value and the compares around it.

### The rule

`CardMarkRule` takes a `CardMarkModel` (`Aarch64CardMarkModel`, `X86CardMarkModel`, or
`CardMarkModel.forArchitecture(os.arch)`) and finds card marks in hot loops: a byte store
of zero whose address comes, through adds and moves, from a right shift by 7 to 10 (the
card shift, 9 unless `-XX:GCCardSizeInBytes` changes it) of the address of a reference
store in the loop. A byte load of the same card, compared with 0, makes the mark
conditional. G1's post-barrier, which also shifts by 9 and dirties a card, compares the card
with its young value, 2, first, and isn't reported.

Since a contended barrier's cost is sampled elsewhere, findings are ranked by the loop's
samples, and the barrier's own samples (`barrierSamples()`, counting the instruction after
each of its instructions) show what an uncontended barrier costs. For the single-threaded
profile on Linux AArch64:

```java
List<Instruction> code = new Aarch64Disassembler().decodeAll(profile.machineCode().orElseThrow(), profile.address());
List<CardMarkInLoop> findings = new CardMarkRule(new Aarch64CardMarkModel())
        .apply(code, new Aarch64RegisterModel(), i -> profile.count((int) (i.address() - profile.address())));
CardMarkInLoop loop = findings.get(0);
loop.header();                         // +0xb0
CardMarkInLoop.CardMark mark = loop.marks().get(0);
mark.referenceStore();                 // str w13, [x5]
mark.index();                          // lsr x13, x5, #9
mark.dirty();                          // strb wzr, [x19, x13, lsl #0]
mark.conditional();                    // false: -XX:+UseCondCardMark isn't set
loop.samples();                        // 199, all of the method's
loop.barrierSamples();                 // 82, on both marks and the instructions after them
```

A finding says the loop stores references with an unconditional (or conditional) card mark
after each. Whether threads share lines of the card table depends on where their objects
are, which the code doesn't show, and whether that is expensive depends on the machine. If
more than one thread runs the loop, storing into objects within a few kilobytes of each
other, `-XX:+UseCondCardMark` or spreading the objects apart avoids sharing the card
table's lines.

## Finding expensive G1 write barriers

G1 tracks references between regions with its own post-barrier after every reference
store. The barrier filters out what it can as cheaply as it can: a store that stays in its
region (the address and the new value, XORed and shifted by the region size, are zero), a
store of null, and a store into a young region (its card is young). Everything else, which
is mostly references to young objects stored into old ones, runs the slow path: a StoreLoad
fence, a reload of the card, and, when concurrent refinement has cleaned the card since it
was last dirtied, dirtying it and pushing it onto the thread's queue for refinement.

### An old array filled with new objects

```java
static long store(Object[] array, Object[] values, int n) {
    for (int i = 0; i < n; i++) {
        array[i & 1023] = values[i & 15];
    }
    return array.length;
}
```

With G1 and a 128 MiB heap (1 MiB regions), the array either allocated just before each
call, or kept across a full GC (`System.gc()`) so that it is in an old region; the values
always allocated just before:

| stores | JDK 17 (Linux) | JDK 21 (Linux) | JDK 25 (Linux) | JDK 25 (macOS) |
|---|---|---|---|---|
| young array, young values | 0.99 ns/store | 1.00 | 1.02 | 1.04 |
| old array, old values | 0.98 | 0.98 | 0.99 | 1.35 |
| old array, young values | 1.34 | 1.25 | 1.38 | 1.62 |

(Apple M2 cores; Linux in Docker.) In the old-to-young loop on JDK 25 (Linux, AArch64), the
part of the barrier a store crossing regions runs (from the card onwards) and the
instructions just after its parts have 50 of the loop's 198 samples:

```
  bytes                     count  offset  instruction
  91 23 41 39                  14  +0x094  ldrb w17, [x28, #0x48]       ; is marking active (the pre-barrier)
  d1 07 00 35                   0  +0x098  cbnz w17, <pre-barrier>
  d2 01 00 b9                  26  +0x09c  str w18, [x14]               ; the store
  e0 03 12 aa                   0  +0x0a0  mov x0, x18
  d1 01 00 ca                   0  +0x0a4  eor x17, x14, x0             ; address ^ new value
  31 fe 54 d3                   0  +0x0a8  lsr x17, x17, #20            ; >> log2(region size)
  51 01 00 b4                   6  +0x0ac  cbz x17, <done>              ; same region
  20 01 00 b4                  17  +0x0b0  cbz x0, <done>               ; null
  d1 fd 49 d3                   0  +0x0b4  lsr x17, x14, #9             ; the card
  ...
  31 02 0f 8b                   0  +0x0c4  add x17, x17, x15
  2f 02 40 39                  32  +0x0c8  ldrb w15, [x17]
  ff 09 00 71                   6  +0x0cc  cmp w15, #0x2                ; young card
  21 09 00 54                   0  +0x0d0  b.ne <slow path>
  11 0e 00 12                  31  +0x0d4  and w17, w16, #0xf
  ...
  bf 3b 03 d5                   0  +0x1f4  dmb ish                      ; slow path: StoreLoad
  2f 02 40 39                  12  +0x1f8  ldrb w15, [x17]
  cf f6 ff 34                   0  +0x1fc  cbz w15, <done>              ; already dirty
  3f 02 00 39                   0  +0x200  strb wzr, [x17]              ; dirty it
  8f 2b 40 f9                   0  +0x204  ldr x15, [x28, #0x50]        ; and queue it
  ...
```

Within a region, young to young or old to old, the first `cbz` leaves the barrier, and it has
1% of the samples or less. On x86 the same barrier is `xor r14, r13`, `shr r14, 0x14`, ...,
`cmp byte ptr [r14], 0x2`, and on the slow path `lock add dword ptr [rsp - 0x40], 0x0`.
JDK 17's young card value is 4 rather than 2.

### The rule

`G1PostBarrierRule` takes a `CardMarkModel` (the same one as `CardMarkRule`, which also
describes XORs, shifts by a region size and fences) and finds G1 post-barriers in loops by
their shape: an XOR of a reference store's address with another register, shifted right by
20 to 29 (1 MiB to 512 MiB regions), and a card index (a shift by 9) of the same address
whose card is compared with a non-zero constant, the young card value. Serial and Parallel
card marks, unconditional or conditional, compare with 0 or not at all, and aren't
reported. The barrier's instructions are everything that uses the XOR's and the card
index's results, and the fences in their blocks. Its samples are only on what a store
crossing regions runs past the region filter (the card index and what uses it, and the
fences), and on the instruction after each. The pre-barrier, the store itself and the
region filter aren't counted: every reference store runs them, whatever it stores. In a
short loop they take their share of the samples regardless: on a GitHub Actions runner,
stores within a region put 12% to 14% of their loop's samples on the region filter and the
instructions next to it, and none past it.

A loop is reported when it is hot (10% of the method's samples) and its barriers, past the
region filter, have at least 5% of its samples. Stores crossing regions had 13% to 80% in
the recorded listings, stores within a region none. For the loop above:

```java
List<Instruction> code = new Aarch64Disassembler().decodeAll(profile.machineCode().orElseThrow(), profile.address());
List<G1PostBarrierInLoop> findings = new G1PostBarrierRule(new Aarch64CardMarkModel())
        .apply(code, new Aarch64RegisterModel(), i -> profile.count((int) (i.address() - profile.address())));
G1PostBarrierInLoop loop = findings.get(0);
loop.barrierShare();                       // 0.25
G1PostBarrierInLoop.Barrier barrier = loop.barriers().get(0);
barrier.referenceStore();                  // str w18, [x14]
barrier.regionCheck();                     // eor x17, x14, x0
barrier.regionSize();                      // 1 MiB
barrier.youngCheck();                      // ldrb w15, [x17]
barrier.instructions();                    // eor ... cmp w15, #0x2, dmb ish, ldrb, cbz, strb wzr, the queueing
```

The recorded `list.add` and `Integer[]` boxing loops (from the allocation section) are
reported too: their boxes are young, and the list's array and the `Integer[]` had survived
earlier collections.

### Storing a reference back where it came from

[RoaringBitmap #294](https://github.com/RoaringBitmap/RoaringBitmap/pull/294) (2018) sped up
appending to bitmaps, by about 13% in its benchmark with G1, by not storing a container
back into the field it came from when `add` returned the same one:

```java
// before
container = container.add(lowbits(value));
// after
C tmp = container.add(lowbits(value));
if (tmp != container) {
  container = tmp;
}
```

G1's post-barrier doesn't check whether a store changes anything, only whether it crosses
regions, and the appender lived much longer than its containers. The same in miniature,
with `add` kept out of line as `Container.add` was (it was polymorphic) and returning
`this`, the appender promoted by a full GC and the container allocated after it (G1,
`-Xmx128m`):

```java
static long selfAssigning(Appender appender, int n) {
    for (int i = 0; i < n; i++) {
        appender.container = appender.container.add(i);
    }
    return appender.container.count;
}
```

| | JDK 17 (Linux) | JDK 21 (Linux) | JDK 25 (Linux) | JDK 25 (macOS) |
|---|---|---|---|---|
| `add` out of line, self-assigning | 4.01 ns/add | 4.14 | 3.88 | 2.32 |
| `add` out of line, checked first | 1.96 | 3.36 | 2.19 | 2.04 |
| `add` inlined, self-assigning | 2.83 | 1.94 | 2.79 | 1.17 |
| `add` inlined, checked first | 0.52 | 0.49 | 0.49 | 0.49 |

(Apple M2 cores; Linux in Docker.) Checked first, the store goes from the loop altogether:
with `add` out of line the branch around it is never taken, and C2 compiles it as an
uncommon trap; inlined, C2 knows `add` returns `this`. Self-assigning, every call stores
across regions into a card that isn't young, and runs the slow path. On JDK 25 (Linux,
AArch64), `add` out of line:

```
  bytes                     count  offset  instruction
  6d fe ff 97                   0  +0x06c  bl <Container.add>
  ...
  8a 23 41 39                   5  +0x07c  ldrb w10, [x28, #0x48]
  0a 07 00 35                   0  +0x080  cbnz w10, <pre-barrier>
  eb 03 00 aa                   0  +0x084  mov x11, x0
  ab 03 00 b9                   6  +0x088  str w11, [x29]               ; appender.container = what add returned
  aa 03 00 ca                   0  +0x08c  eor x10, x29, x0             ; the appender's field ^ the container
  4a fd 54 d3                   0  +0x090  lsr x10, x10, #20
  4a 01 00 b4                   0  +0x094  cbz x10, <done>
  20 01 00 b4                   1  +0x098  cbz x0, <done>
  aa ff 49 d3                   0  +0x09c  lsr x10, x29, #9
  ...
  4c 01 40 39                  10  +0x0b0  ldrb w12, [x10]
  9f 09 00 71                   0  +0x0b4  cmp w12, #0x2
  81 07 00 54                   0  +0x0b8  b.ne <slow path: dmb ish, ...>
```

`G1PostBarrierRule` reports the loop (the barrier has 16 of its 38 samples; most of the
method's time is in `add`), and finds no barrier in the checked loop. With `add` inlined on
JDK 17, the barrier checks the appender's own address (`x27`), which the loop never writes:
the rule treats a register the loop doesn't write as a value's source in its own right, so
it still ties the barrier to its store.

## Finding slow instructions

Some instructions cost many times what the ones around them do: an integer division takes
10-20 cycles where an add takes one, and the divider takes no new division until it is
nearly done with the last. Timer samples show where the time goes, but not that an
instruction is expensive, and a few divisions among dozens of cheap instructions are easy
to miss. What an instruction costs depends on the core, so the agent records which CPU the
JVM ran on, and `analyse` looks its instructions up in tables of LLVM's model of that core:
latency, reciprocal throughput, micro-ops and the execution units each one occupies.

### Dividing, and dividing on the carried chain

```java
static long divide(int[] a, int[] b) {
    int sum = 0;
    for (int i = 0; i < a.length; i++) {
        sum += a[i] / b[i];
    }
    return sum;
}

static long remainderChain(int[] a, int modulus) {
    int r = 1;
    for (int i = 0; i < a.length; i++) {
        r = (r * 31 + a[i]) % modulus;
    }
    return r;
}
```

Over 4,096 random `int`s (divisors from 1 to 1000), with the kernels kept out of line, on
an M2 (macOS, JDK 25):

| kernel | ns/element |
|---|---|
| `sum += a[i] * b[i]` | 0.204 |
| `sum += a[i] / b[i]` | 0.577 |
| `r = (r * 31 + a[i]) % modulus` | 3.995 |
| `sum += Math.sqrt(a[i])` (`double[]`) | 0.849 |
| `x = Math.sqrt(x + a[i])` | 4.546 |

The divisions in `divide` are independent of each other, so they overlap, and the loop is
held up by how fast the divider takes new ones. In `remainderChain` each division needs the
last one's remainder, so every element waits for a division, a multiply-subtract and three
more instructions: seven times slower per element. Recorded for 5 s with the two kernels
taking turns, `hotspots` says which:

```
$ instructive hotspots slow.rec
Recording slow.rec
  OpenJDK 64-Bit Server VM 25+36-3489 (Java 25), Mac OS X aarch64, G1 GC, 8 CPUs
  Apple M2; instruction costs: identified as apple-m2 (Apple M2)
  5.0 s in 1 window(s); 463 samples of CPU time: 458 compiled (98.9%), 0 interpreted, 0 stub, 5 native, 0 unknown

Top 3 of 3 compiled methods by samples:

#1 Slow.divide([I[I)J
   tier 4 (C2), compile id 21: 229 samples, 49.5% of all, 50.0% of compiled
   SlowInstruction: loop +0x90 (229 samples): 4 sdiv (latency 10, 1 per 10 cycles) at +0xb4, +0xc0, +0xc8, +0xd0; 131 samples (57%) on them and just after; throughput-bound: CyUnitIntDiv is busy 40 cycles per iteration, 40 of them for slow instructions (carried cycle 8)

#2 Slow.remainderChain([II)J
   tier 4 (C2), compile id 31: 228 samples, 49.2% of all, 49.8% of compiled
   LongDependencyChain: loop +0x90: recurrence of 40 dependent instructions carried in x11 (+0x98 add, +0x9c sdiv, +0xa0 msub, +0xa4 lsl, +0xac sub, +0xb0 add, ... (40 in all)); 212 of the loop's 228 samples on its 49 instructions
   SlowInstruction: loop +0x90 (228 samples): 8 sdiv (latency 10, 1 per 10 cycles) at +0x9c, +0xb4, +0xcc, +0xe4, ...; 217 samples (95%) on them and just after; latency-bound: the cycle carried in x11 takes 152 cycles per iteration, 80 of them in slow instructions
...
```

C2 unrolled `divide` four times and `remainderChain` eight. For `divide`, the four `sdiv`s
occupy the integer divider for 40 of the model's cycles per iteration, against 8 for the
carried sum: the divider is the bottleneck. For `remainderChain` the carried cycle is the
bottleneck: 152 cycles per iteration, 80 of them in its eight divisions. `profile` shows each
instruction's cost beside its samples:

```
$ instructive profile slow.rec 1
#1 Slow.divide([I[I)J
  tier 4 (C2), compile id 21, 488 bytes at 0x116ebd600, 229 samples
  lat, rtput: latency and reciprocal throughput in cycles on apple-m2 (identified as apple-m2 (Apple M2))

  offset    instruction                     lat  rtput    count        %
  +0xa0     ldp w16, w0, [x11, #0x10]         4   0.50        2    0.87%
  +0xa4     ldp w17, w3, [x13, #0x14]         4   0.50        2    0.87%
  +0xa8     ldr w1, [x11, #0x18]              4   0.50       39   17.03%
  ...
  +0xb0     ldr w12, [x11, #0x1c]             4   0.50        6    2.62%
  ...
  +0xb8     ldr w13, [x13, #0x1c]             4   0.50       47   20.52%
  +0xbc     cbz w17, 0x116ebd75c <+0x15c>     0   0.50        2    0.87%
  +0xc0     sdiv w16, w0, w17                10  10.00       57   24.89%
  ...
  +0xc8     sdiv w17, w1, w3                 10  10.00       22    9.61%
  ...
  +0xe0     add w4, w4, #0x4                  1   0.25        3    1.31%
  ...
  +0xe8     cmp w4, w19                       2   1.00       49   21.40%
```

Samples don't land only on the divisions: the loads between them (`+0xa8`, `+0xb8`) and
the loop's compare (`+0xe8`) have about as many. A timer interrupt is taken a few
instructions after the one holding up retirement, so the rule counts the samples of the few
instructions after each slow one, and of those waiting for its result, up to 4 dependencies
away: 131 of the loop's 229 here. In `remainderChain` most samples land on the load three
instructions after each `sdiv`, and none on the `sdiv`s themselves. Where they land
depends on the core: on a Neoverse N2 (a GitHub Actions runner), 82% of `remainderChain`'s
samples were on the `add` just before each `sdiv`, which waits for the previous `sdiv`
through `msub`, `lsl` and `sub` (`slow-remainder-chain-neoverse-n2.tsv`).

**The costs are LLVM's model, not measurements.** LLVM's only Apple model is the 2013
Cyclone core's: it charges an `sdiv` 10 cycles and the divider one every 10, but `divide`
runs at about 2 cycles per element on an M2 (0.577 ns at 3.5 GHz), and a square root at
about 3. The model is right that the divisions are what makes `divide` nearly three times slower
than the multiply, and that `remainderChain` waits for them; it overstates by how much.
It also has no cost for a vector `fsqrt` (JDK 17 vectorises `sqrtSum` on AArch64), so it
reports nothing there; Neoverse's models have one. Other models have their own gaps:
LLVM's Skylake costs `idiv r32` like `idiv r64` (102 cycles of latency; measured around 26).

### Which core

The agent writes the CPU's identification into the recording's header (format 1.1, see
`recording/FORMAT.md`): on Linux, the vendor, family and model from `/proc/cpuinfo` on
x86-64, the implementer and part of each kind of core on AArch64; on macOS, the model name
(`Apple M2`) from `sysctl`. `Microarchitecture.of(environment)` names it as an LLVM CPU
(`neoverse-n1` for Graviton2's `0x41:0xd0c`, `znver3` for an EPYC 7763), as LLVM's own host
detection would, and loads its table. Docker on an M2 hides the core's part number, but not
that it is Apple's. Where the CPU isn't recorded (older recordings), isn't recognised, or
the JVM's x86-64 code ran under a translator (Rosetta 2, which Docker on Apple silicon
uses for `linux/amd64`), a common core is assumed: Neoverse N1 for AArch64, Skylake for
x86-64. The report's header says which, and why.

The tables, in `analyse/src/main/resources/instructive/analyse/costs`, are generated by
`analyse/tools/costs` from `llvm-mca`'s instruction tables for 75 LLVM CPUs, which share 34
scheduling models (every Apple core has the same one, Cortex-A76's is Neoverse N1's, Zen 5's
is Zen 4's). They are one file per architecture in the format of `analyse/ILX.md`, where
instructions that cost the same on every model share one row of costs: 177 KB in the jar
for both. Costs are keyed by instruction shape, the mnemonic and its
operands' kinds (`sdiv W, W, W`, `add R32, dword ptr [M]`), so a cost measured for one
instruction covers every instruction of its shape, with specific shapes kept where the
model distinguishes them: zeroing idioms (`xor eax, eax` has no latency), Neoverse's free
shifts of up to 4 (`add x0, x1, x2, lsl #2`). Of the instructions in the rules' recorded
listings, at least 97% have a cost on every table of their architecture.

### The rule

`SlowInstructionRule` looks at hot innermost loops (10% of the method's samples) and at the
code outside loops. A compute instruction (no loads, stores, atomics or branches: other
rules cover those) is slow if

- its **throughput is low**: a reciprocal throughput of at least 2 cycles, because it isn't
  pipelined (division, square root) or its micro-ops compete for one port (x86's `phaddd`,
  which JDK 17 uses to reduce vectors in every iteration of an `int` sum; one per 2 cycles
  on Skylake, one per cycle on Ice Lake), or
- its **latency is high and exposed**: at least 5 cycles and 3 times the median of its
  region, and outside loops or on the loop's longest carried cycle. Anywhere else in a loop,
  the core overlaps iterations and hides it: C2's vectorised `pmulld`, 10 cycles on
  Skylake, isn't reported. A load folded into an x86 instruction doesn't count towards its
  latency: that is the cache's.

Each slow instruction's samples are its own, those of the 4 instructions after it in its
block and those of the instructions that wait for its result, up to 4 dependencies away,
each counted once. A region is
reported when its slow instructions have at least 20% of its samples (without samples,
every region with a slow instruction is). The finding also carries the loop's lower bounds
in cycles per iteration, as if every instruction ran each iteration: the longest carried
cycle's latency, the busiest execution unit's cycles and the micro-ops over the dispatch
width. Whichever is largest says what kind of bottleneck the loop has. For the profiles
above:

```java
InstructionCosts m2 = Microarchitecture.of(recording.environment()).orElseThrow().costs();
List<SlowInstructions> found = new SlowInstructionRule(m2).apply(code, new Aarch64RegisterModel(), samples);
SlowInstructions divide = found.get(0);
divide.instructions();       // the 4 sdivs, each lowThroughput(), none onRecurrence()
divide.busiestUnit();        // CyUnitIntDiv
divide.unitCycles();         // 40.0
divide.recurrenceLatency();  // 8: the sum's adds
// remainderChain: 8 sdivs, each onRecurrence(); recurrenceLatency() 152, unitCycles() 80.0
```

What is slow depends on the core. On Neoverse N1 a vector multiply-accumulate takes 5 cycles,
one every 2, and C2's vectorised `sum += a[i] * b[i]` chains eight `mla`s through one
accumulator per iteration: 40 cycles of carried latency, reported. Neoverse V2's take 4
cycles, two a cycle, and it isn't.
`agent-test`'s `SlowInstructionTest` (both architectures) checks `divide`, `remainderChain`,
a square root on the carried chain and three dependent remainders in a method without a
loop are reported, on the core the test runs on. Outside loops the rule assumes the
caller waits for the result, so each call there takes the last one's: when the calls were
independent, a Neoverse N2 overlapped them, and the method had 7 of the second's samples,
none near its divisions. It also checks that a vectorised multiply's latency isn't
reported. Its throughput can be: on a Granite Rapids CI runner, LLVM's model puts C2's 512-bit
`vpmulld` at one every 2 cycles, both micro-ops on port 0: the four in an iteration keep
that port busy 8 of its 8.9 cycles, against 4.5 to dispatch the loop, so it is reported as
throughput-bound (`x86/slow-multiply-avx512.tsv`).
Under Rosetta, where samples land in the translated code rather than where an x86 core's
would, it doesn't require the slow instructions to have a share of the samples.

## Finding low IPC

Timer samples say where a method spends its time, not how well the core runs it: a loop
can be hot because it does a lot of work at 4 instructions a cycle, or a little at 0.5. The
agent has no performance counters to measure instructions per cycle, so `analyse` infers it
from the code and the core's costs. It takes the instructions in the Gantt chart `gantt`
draws by default (one iteration of the hottest innermost loop, or the method from its entry
if no loop has samples) and counts the cycles an iteration takes once iterations overlap,
as they do on an out-of-order core. The chart's model schedules the iteration again and
again, back to back: instructions dispatch in order at the core's width, each kind within
its throughput, and each waits for the registers it reads, including those the previous
iteration wrote. Control flow latency is hidden: no instruction waits for a branch (as if
predicted correctly), and the loop control isn't held back until the iteration ends, as it
is in the chart. The cycles per iteration are the rate at which iterations complete, past
the start-up. That is whichever bound is tightest: the loop's carried chain, its busiest
kind of instruction, or its dispatch. Where a loop branches, there is a path per way
through its blocks, from the loop's first block to its back-edge. Each path counts its own
instructions once and runs back to back, on its own timing (the chart times the code after
a join from its hottest way in). The IPC is then a range over the paths the samples say are taken. A
path through an arm the chart greys out (no samples where its sibling has some) is left
out, as if only the sampled arm were taken. So are paths that leave the loop, if any path
goes round it. A method without a sampled loop is one pass, with the same rules.

`hotspots` prints the IPC under each method, `profile` prints it in its header, and the
chart prints it above itself. The chart itself is unchanged: one iteration on its own. The
hashCode chart in [The chain, cycle by cycle](#the-chain-cycle-by-cycle), which has one path, is 31 cycles wide,
but overlapped, an iteration takes 24 cycles: the carried `lsl`, `sub` and `add` of 8
elements. That is an IPC of 1.50 on Neoverse N1's costs (0.90 on the M2 model, whose
register `add` and `sub` take 2 cycles).

### Some recorded loops

The rules' listings were recorded on an M2 (macOS, or Linux in Docker), whose LLVM model
dispatches 6 micro-ops a cycle; Neoverse N1's dispatches 3:

| listing | what it does | instructions | cycles (M2 model) | IPC (M2 model) | IPC (Neoverse N1 model) |
|---|---|---|---|---|---|
| `daxpy.tsv` | `y[i] += a * x[i]`, vectorised | 46 | 8 | 5.75 | 1.53 |
| `intersect.tsv` | `c[i] = a[i] & b[i]` on `long[]`, vectorised | 39 | 8 | 4.88 | 1.39 |
| `store-ints.tsv` | `array[offset + (i & 7)] = values[i & 15]`, unrolled, independent | 54 | 16 | 3.38 | 2.70 |
| `linked-list-sum.tsv` | summing a `LinkedList<Integer>`: two dependent loads per element | 20 | 8 | 2.50 | 2.50 |
| `sum.tsv` | `sum += data[i]`, unrolled into one accumulator | 35 | 32 | 1.09 | 2.19 |
| `slow-divide.tsv` | `sum += a[i] / b[i]`: the divider takes one every 10 cycles | 24 | 40 | 0.60 | 1.20 |
| `slow-remainder-chain.tsv` | `r = (r * 31 + a[i]) % modulus` | 52 | 152 | 0.34 | 0.38 |

With branches, the range shows what the data does. `if-else-random.tsv` (a four-way
if/else chain over random values) takes all 16 of its paths: 1.86-2.36 on Neoverse N1. Its
sorted twin `if-else-sorted.tsv` takes one: the other arms have no samples, so it is 2.21.

The core matters. On the M2 model the vectorised loops are bound only by their loads and
stores. Neoverse N1's model counts a `ldr q` as 2 micro-ops and a `str q` as 4, so its 3-wide
dispatch bounds `daxpy` at 30 cycles an iteration. The model is the Gantt chart's:
registers renamed, LLVM's latencies and throughputs, every load hitting the first-level
cache. So the IPC is what the instructions allow, not what was measured: the linked list's
cache misses and the divider's real speed (see [Finding slow
instructions](#finding-slow-instructions)) aren't in it.

### The rule

`LowIpcRule` reports a method whose inferred IPC is below 2 (`DEFAULT_MAXIMUM_IPC`) on every
taken path, with the region, its instructions and cycles (ranges, with several paths), its
samples and the core's dispatch width. A two-way branch over random data is reported on
AArch64 (1.57-1.71 on N1) but not on x86 (1.93-2.07 on Skylake). For `slow-divide` on
the M2:

```
LowIpc: loop +0x90 (84 samples): inferred IPC 0.60: 24 instructions in 40 cycles per iteration, iterations overlapped, on a core dispatching 6 a cycle
```

The finding says the instructions wait, for each other across iterations or for a busy unit,
and other rules usually say why: the chain, the division, the pointer chase. `gantt` shows
one iteration's dependencies. Of the recorded listings, 22 of the 89 on AArch64 (Neoverse
N1's model) and 13 of the 81 on x86-64 (Skylake's) are under 2 on every taken path. They are divisions, chains
of remainders and square roots, sums carried in one register (hashCode, `long` counters), a
branch on every element, and on N1 the vectorised loops.

## Finding code made not entrant

A compilation stops being entered when HotSpot makes it *not entrant*: C1 code (tiers 1-3)
when a higher tier's compilation replaces it, as tiered compilation does to every hot
method, and C2 code (tier 4) when it is deoptimised, because an assumption it was compiled
under failed (an uncommon trap taken too often, a class loaded that breaks a class
hierarchy assumption), or when it is recompiled. On AArch64 HotSpot marks it by writing a
branch over the `nop` at the method's verified entry, to a stub that sends calls still
arriving to the method's current code. Calls and loops already running in it go on, and
are sampled. The agent copies a method's code when it records it, so code marked before
then is recorded with its entry patched, and the rest of it as it was compiled.

### A C1 compilation replaced by C2

The base64 program's `run` was compiled by C1 at tier 3 and then by C2. The recording has
both, and the C1 code starts with the patched entry: the body after it, from the stack
bang on, is reached by nothing else.

```
$ instructive profile base64.rec 2 --range 0x0-0x40
#2 Base64Rec.run([B[BJ)J
  tier 3 (C1, full profiling), compile id 370, 992 bytes at 0x10dba1bc0, 1 samples
  ...
  offset    instruction                  lat  rtput    count        %
  +0x0      b 0x1150a7000                  0   0.50
  +0x4      sub x9, sp, #0x14, lsl #12     1   0.25
  +0x8      str xzr, [x9]                  4   0.50
  +0xc      sub sp, sp, #0x90              1   0.25
  +0x10     stp x29, x30, [sp, #0x80]      6   0.50
```

`hotspots` reports it, with the compilation level first, since that says why it happened:

```
#2 Base64Rec.run([B[BJ)J
   tier 3 (C1, full profiling), compile id 370: 1 samples, 0.4% of all, 0.4% of compiled
   ...
   NotEntrant: tier 3 (C1, full profiling) code, compile id 370, made not entrant: its entry at +0x0 is now
   b 0x1150a7000, a jump to a stub; C1 code is made not entrant when a higher tier's compilation replaces it.
   Shown as compiled, before it was marked; its 1 samples were taken while it ran
```

A tier 3 finding is tiered compilation working as it should; its samples are time spent
before C2's code took over. A tier 4 finding is worth a look: the method was deoptimised,
and its samples, the code charted and the other findings describe code the program no
longer runs. Look for the method's later compilation in the same recording, and for the
reason in a JIT log (`-Xlog:jit+compilation=debug`, "made not entrant").

### The rule

`NotEntrantRule` finds the branch through `ControlFlowGraph.isPatchedEntry`: an
unconditional branch out of the method at its first instruction, or at a branch target
(a virtual method's verified entry follows its inline cache check), followed by an
instruction nothing reaches. The graph continues from the branch into the body, so the
rules and `gantt --method` see the code as compiled (before, `gantt --method` drew the
one branch); `gantt` tags the branch's row `not entrant`. The finding covers all the
method's samples, so it is never left out as minor:

```java
List<NotEntrant> found = new NotEntrantRule().apply(code);
found.get(0).entry();   // b 0x1150a7000 at +0x0 (not-entrant-c1.tsv)
```

Only AArch64's patch has been seen. On x86-64 the patch is a 5-byte jump written over a
longer first instruction, and what follows it may not decode as the code did, so a
patched x86-64 method may not be found or charted well.

## Finding register spills

AArch64 has 31 general purpose registers and x86-64 16, and HotSpot reserves a few of
them (the thread, the heap base, the frame). A loop that keeps more values live than are
left spills: C2 stores some to stack slots and loads them back where they're used. It
spills for two reasons, which the finding tells apart:

- **register pressure:** the loop itself keeps too many values: accumulators, array
  bases, invariants, partial results;
- **a call in the loop:** HotSpot's compiled code keeps nothing in registers across a
  call, so C2 may keep a value live across the loop's call in a stack slot throughout the
  loop, reloading it wherever it's used.

Not every stack access in a loop is a spill. The calling convention needs some, however
many registers are free, and these are labelled `call save` and `call restore` and left out
of the finding:

- every value live across a call is stored just before it and loaded just after: around a
  call the loop makes, and on slow paths around calls into the runtime (allocation) and
  before uncommon traps;
- a call into the VM's own C++ code (a GC barrier's slow path) saves the registers the C
  calling convention lets the callee overwrite, pushing them below the stack pointer
  (`stp x1, x3, [sp, #-0x50]!`) and popping them after (`ldp x1, x3, [sp], #0x50`).

A store is a call save when every load of its slot reachable from it (following the code
forward, before the slot is overwritten) either comes after a call or fetches a value for
the call that follows it: between that load and the call there are only other stack
accesses and instructions writing the registers a call takes (its arguments, the inline
cache, its target), as in `ldr x10, [sp, #0x40]; add x0, x10, #0x10; bl` (`list-add`'s
array growth passing the old array to `arraycopy`). Such a load is labelled `loaded for a
call` (`loaded for a slow-path call` off the loop's usual path). A load is a call restore
when, following it back, every path reaches a call or a call save before any other store
of its slot. An access that moves the stack pointer is a push or pop. Slots are compared by the bytes they cover (`FrameModel.stackSlot`:
`ldp w13, w12, [sp, #0x10]` covers 8 bytes at 0x10). Those on a slow path are labelled
apart, `saved for a slow-path call` and `restored after a slow-path call`: a store whose
next control flow instruction is the call, or a load whose previous one is, in a block
that doesn't run every iteration (an allocation's runtime call, an uncommon trap, a
barrier's call into the VM). Across the recorded listings 606 of the 883 stack accesses
in loops are a call's, 484 of them a slow path's. A store whose value is loaded on one
path after a call and on another with no call (`list-add`'s array growth, where small
copies are made inline) stays a spill.

C2 also spills into the floating point registers, which are otherwise idle in integer
code: on x86-64 a `movq xmm0, rsi` puts a pointer in `xmm0`, and `movq rsi, xmm0` brings it
back, with no floating point instruction reading it in between. Such moves are cheaper
than a store and a load, but they're still instructions on the path, a few cycles' latency
each way.

### Too many accumulators

A loop updating 36 `long` accumulators per element:

```java
for (int i = 0; i < a.length; i++) {
    long v = a[i], w = b[i];
    s0 = s0 * 3 + (v ^ s1) + w;
    s1 = s1 * 5 + (v ^ s2) + w;
    ...
    s35 = s35 * 73 + (v ^ s0) + w;
}
```

C2 keeps most of the accumulators, and even the arrays' addresses, in stack slots (M2,
JDK 25):

```
$ instructive profile pressure.rec 1 --range 0x294-0x2e4
#1 Pressure.pressure([J[J)J
  tier 4 (C2), compile id 352, 2528 bytes at 0x114b2e8c0, 189 samples
  ...
  offset    instruction                  lat  rtput    count        %
  +0x294    sbfiz x10, x25, #3, #32        1   0.50
  +0x298    ldr x12, [sp]                  4   0.50
  +0x29c    add x12, x12, x10              2   1.00
  +0x2a0    ldr x13, [sp, #0x8]            4   0.50
  +0x2a4    add x10, x13, x10              2   1.00
  +0x2a8    ldr x21, [x10, #0x10]          4   0.50        1    0.53%
  +0x2ac    ldr x20, [x12, #0x10]          4   0.50
  +0x2b0    ldp x10, x12, [sp, #0x188]     4   0.50
  +0x2b4    eor x13, x12, x20              2   1.00
  ...
  +0x2d4    str x10, [sp, #0x188]          4   0.50        1    0.53%
```

```
   RegisterSpill: loop +0x294 (188 samples): 59 stack spill(s) and 95 reload(s), register pressure;
   133 samples (71%) on the reloads and the instruction after each; on the carried cycle: +0x2b0 ldp,
   +0x2d4 str, +0x4c8 ldr, +0x7c4 str (a store-to-load round trip through a stack slot each iteration)
```

The accumulator in `[sp, #0x188]` is loaded at `+0x2b0`, updated and stored back at
`+0x2d4`: every iteration its value goes through memory, and the next iteration waits for
the store to be forwarded to its load. Timed per accumulator update, on an M2 with JDK 25
(the same kernel with fewer accumulators, 4096 elements):

| accumulators | ns/element | ns/update |
|---|---|---|
| 12 | 3.47 | 0.289 |
| 24 | 8.39 | 0.349 |
| 36 | 13.24 | 0.368 |

At 12 every accumulator fits in a register; at 36 each update costs 27% more. Splitting
such a loop into passes over fewer values each, or keeping fewer values live, brings it
back into registers.

### Parking values in floating point registers

On x86-64 (recorded under Rosetta, JDK 25), `sum += a[i] / b[i]` with C2's unrolled loop
needs `rax` and `rdx` for every `idiv`, and C2 parks values in `xmm` registers to make
room. `slow-divide.tsv`'s loop moves three values out (`movd xmm2, eax`, `movq xmm0, r10`,
`movd xmm1, r10d`) and six back, keeps the sum itself in `[rsp]` (`add eax, dword ptr
[rsp]` ... `mov dword ptr [rsp], r9d`, a round trip on its carried cycle), and has 14% of
its samples on the reloads and their users. `gantt` labels each such move `register
spill`, like the stack slots' `stack spill` and `stack reload` (and a call's `call save`
and `call restore`, or on a slow path `saved for a slow-path call` and `restored after a
slow-path call`).

### Values kept across a call

`sum += a[i]` with an uninlined `limit(a)` in the loop's condition (`sum-with-call-in-condition.tsv`,
Linux AArch64, JDK 25) stores the array, its length and the sum before the `bl` and loads
them after: all call saves and restores, so nothing is reported, though 21 of the loop's 27
samples land on the `ldp` after the call (inlining the call, which is too big or excluded,
is the fix there; `NotUnrolledLoop` reports the loop). With a megamorphic call
(`megamorphic-call-jdk25.tsv`) C2 also keeps the array in `[sp]`, stored before the loop
and reloaded each iteration before the call: a stack reload, of a loop that calls. A call
only counts as the loop's when it's in a block with samples or that runs every iteration,
so a slow path's runtime call (G1's post-barrier in `x86/g1-old-to-young-*.tsv`) doesn't
make a loop's spills look like values kept across a call.

### The rule

`Spills.find` (shared with `gantt`'s roles) finds the spills: inside loops, stores to and
reads of stack slots (on x86 a reload may be folded into an instruction, `add eax, dword
ptr [rsp]`); throughout the method, moves of a general purpose register into a floating
point one (`SpillModel`: x86 `movd`/`movq`, AArch64 `fmov` and lane moves) whose value only
moves back, and the moves back of such values. `RegisterSpillRule` reports a hot innermost
loop (10% of the method's samples) with spills of its own when either:

- its reloads and the instruction after each hold 20% of the loop's samples. A spill's own
  samples aren't counted: a store or a move out rarely stalls, and what lands on one is
  mostly the stall of the instruction before it (`switch-sorted.tsv` on x86 parks an array
  base right after a load, and 29 of the loop's 99 samples land on that move);
- a spill runs every iteration on a carried cycle with real work on it: a register
  recurrence through a floating point register, or a stack slot reloaded and stored back
  with a value computed from it. A cycle of nothing but copies (a value the loop never
  changes, parked and fetched back) lengthens no computation and isn't counted.

```java
List<RegisterSpills> found = new RegisterSpillRule(frames, new Aarch64SpillModel())
        .apply(code, registers, samples);
found.get(0).registerPressure();   // true (register-pressure.tsv)
found.get(0).aroundCall();         // false
found.get(0).carried();            // ldp +0x2b0, str +0x2d4, ...
```

## Finding short vectorised loops

C2 doesn't compile a vectorised loop as one loop but as several, each entered through a
guard on the trip count:

- a scalar **pre-loop**, running the first iterations one element at a time before the
  vector loop starts;
- the vector **main loop**, unrolled, inside an outer loop that polls for safepoints;
- **post-loops** finishing the elements left over: on JDK 21+ a vector drain loop, one
  vector an iteration, then a scalar loop.

On long arrays nearly all the time is in the main loop. On short ones the pre- and
post-loops take a large share, and with the call's fixed costs the time per element goes
up several times.

### `c[i] = a[i] + b[i]` on short arrays

The same method, kept out of line and called with arrays of one length per JVM (M2,
JDK 25):

| elements | ns/call | ns/element | main loop | pre-loop | drain loop | scalar post-loop |
|---|---|---|---|---|---|---|
| 15 | 6.52 | 0.435 | 28 | 12 | 19 | 18 |
| 33 | 7.58 | 0.230 | 56 | 15 | 15 | 28 |
| 67 | 10.93 | 0.163 | 85 | 35 | 4 | 14 |
| 1000 | 62.25 | 0.062 | 164 | 8 | 1 | 0 |

The last four columns are samples in each loop. At 15 elements `hotspots` reports:

```
#1 Short.add([I[I[I)V
   tier 4 (C2), compile id 350: 178 samples, 94.7% of all, 95.2% of compiled
   inferred IPC 5.33: 16 instructions in 3 cycles per iteration of loop +0xe4, iterations overlapped
   PrePostLoop: loop +0xe4 (vectorised): 49 of 77 samples (64%) are in its pre- and post-loops, 28 in the
   loop itself (pre-loop +0x8c 12, post-loop +0x168 (vectorised) 19, post-loop +0x19c 18): short trip
   counts, few elements per call go through the vector loop
```

The loops hold only 77 of the method's 178 samples: the rest are the call's own costs, its
entry, the length checks and the guards between the loops, and the frame's teardown (26 on
the `ldp x29, x30` before returning). Both shrink per element only with longer arrays:
batch the work into fewer calls over more elements. At 1000 elements the pre-loop's 8
samples are under 5% of the loops', and nothing is reported.

The scalar post-loop `+0x19c` handles one element an iteration, which `NotUnrolledLoopRule`
would report on its own; a reported pre- or post-loop isn't.

### The rule

`PrePostLoopRule` ties the loops together by the index they hand on, since they're laid out
apart and entered through guards: a pre-loop is an innermost loop whose value the main loop
takes, a post-loop one that takes the main loop's. It follows register dependencies
through code outside innermost loops (the guards, and the outer loop's instructions), and
counts a value carried out of the other loop round its back-edge, the way an index leaves a
loop. Each vector innermost loop, the hottest first, is a main loop, with the loops linked
to it. A group is reported when it has at least 10% of the method's samples and its pre- and
post-loops more than 10% of the group's:

```java
List<PrePostLoops> found = new PrePostLoopRule(new Aarch64VectorisationModel()).apply(code, registers, samples);
found.get(0).preLoops();      // +0x8c, 12 samples (vector-pre-post-15.tsv)
found.get(0).postLoops();     // +0x168 (vectorised) 19, +0x19c 18
found.get(0).edgeSamples();   // 49 of totalSamples() 77
```

Every vectorised listing recorded, AArch64 (NEON and SVE) and x86-64, has one pre-loop
before its main loop and its post-loops after it. On x86-64 there's no short-array
recording: the rule is tested on `x86/add.tsv` with samples moved into its post-loop.

## Finding stack spills where the samples land

`RegisterSpillRule` looks at a hot loop as a whole. `StackSpillRule` looks at each spill:
it traces every reload of a stack slot back to the stores that reach it, and reports a
spill when the samples on its reloads and on the instructions depending on them (up to 4
dependencies on) are at least 5% of the method's. A reload's consumers wait for it, so if
the reload stalls (its store not yet forwarded, the slot's cache line gone), the samples
land on the reload and on what waits for it. That makes the spill a potential cause of
those samples, and the finding says where to look: which register was spilled, at which
stack offset, which reloads have the samples, and why the value was spilled.

The reason is the register allocator's:

- **register pressure:** no call comes between the spill and a reload, so more values were
  live there than there were registers;
- **a call:** every way from the spill to its reloads goes through a call, and compiled
  code keeps nothing in registers across a call, so the value was kept in the frame. The
  finding names the first call on the way.

`ClassType.contains` in javac (`perf/javac.rec`, M2, JDK 25) loads the receiver's class
word at `+0x88`, makes a megamorphic call at `+0xb0`, then compares the class word with a
constant at `+0xe4`. The class word is kept in `[sp, #0x8]` across the call:

```
$ instructive profile javac.rec 'Type$ClassType.contains' --range 0x88-0xf0
  offset    instruction                      lat  rtput    count        %
  +0x88     ldr w17, [x15, #0x8]               4   0.50       22   13.66%
  +0x8c     b.ne 0x1153fd578 <+0x3f8>          0   0.50
  +0x90     mov x2, x15                        2   1.00
  +0x94     str w17, [sp, #0x8]                4   0.50
  ...
  +0xb0     bl 0x114e120a0                     0   0.50       25   15.53%
  ...
  +0xe0     ldr w12, [sp, #0x8]                4   0.50       12    7.45%
  +0xe4     cmp w12, w11                       2   1.00
```

```
   StackSpill: x17 spilled to the stack at offset 0x8 (4 bytes) at +0x94, +0x4d0 (kept across the call
   at +0xb0 bl 0x114e120a0), reloaded at +0xe0 ldr (12): 12 samples (7% of the method's) on the reloads
   and the instructions within 4 dependencies of them
```

The same slot is also stored at `+0x4d0`, on another way to the reload. Spills of one slot
that reach a common reload (transitively) are one finding, with every spill listed: the value
stored on each way to its reloads, as when a slot is stored before a loop and again in each
iteration. In `addWithCallInCondition`, an uninlined
call in a loop's condition (`sve/addWithCallInCondition-usesve0.tsv`), the output array kept
in `[sp, #0x10]` across the call and reloaded each iteration has 215 of the method's 1,740
samples (12%) on its reload and the address arithmetic depending on it.

What the samples near a reload are counted from:

- **Pairs along the taken paths:** spills and reloads are paired along the paths the
  samples show are taken (as straight-line chains are, see
  [Finding long dependency chains](#finding-long-dependency-chains)), round loops too. So a
  value spilled before a loop and reloaded in every iteration is paired, as is a value
  spilled at the end of one iteration and reloaded in the next. C2 rotates loops, so a
  loop's block of reloads may be entered only round the back-edge, with what reads them in
  the next iteration.
- **Dependents:** an instruction depending on a reload is counted only in the reload's own
  innermost loop, since a loop the value goes on into has samples of its own work. A
  dependent that loads (an address computed from the value, or x86 arithmetic with a load
  folded in) is neither counted nor followed: a sample lands on the instruction that is
  stalled, so a dependent load's samples are its own load's.
- **Slots:** a slot is the bytes at a constant offset from the stack pointer, compared byte
  by byte across the whole method. An instruction that moves the stack pointer otherwise
  (the prologue's `sub sp`), or stores to the stack at an offset that can't be told, ends
  every slot. A push and its pop (a call into the VM saving registers,
  `stp x1, x3, [sp, #-0x50]!` ... `ldp x1, x3, [sp], #0x50`), the accesses between them,
  and the frame record (`stp x29, x30`) aren't spills.

The samples near a reload may still be its dependents' own work, which is why the finding
is a potential cause, not a measured cost. Most spills share a loop's cost with many others:
in `register-pressure.tsv`'s 36 accumulators each spill has about 5% of the samples, and
only one reaches the threshold. `RegisterSpillRule` reports that loop as a whole.

```java
List<StackSpill> found = new StackSpillRule(new Aarch64FrameModel()).apply(code, registers, samples);
found.get(0).spills();               // +0x94 str w17, [sp, #0x8], +0x4d0 str w17, [sp, #0x8]
found.get(0).slot();                 // StackSlot[offset=8, length=4]
found.get(0).reason();               // CALL
found.get(0).call();                 // +0xb0 bl ...
found.get(0).reloads().get(0);       // +0xe0 ldr w12, [sp, #0x8], its dependents and samples
```

## Using it

### From the command line

`cli/bin/instructive` (laid out with its jars by `./gradlew :cli:dist` in
`cli/build/instructive`) investigates a JVM that is already running, without restarting
it, and is written to be driven by an agent as much as by a person. Attaching speaks
HotSpot's attach protocol directly, so it needs only Python 3 and the agent jar, never a
JVM of its own; analysing a recording needs a JVM (17+) and the `analyse`, `disassemble` and
`recording` jars, and can happen anywhere. Built with `-Pinstructive.nativeImage=true` (see
Building), the tool also holds `lib/instructive-analyse`, the analysis compiled ahead of time
by GraalVM's native-image, which it runs instead of a JVM: a short analysis no longer waits for
the JIT compiler (`INSTRUCTIVE_ANALYSE=java` picks the JVM anyway; if the executable can't
start, the JVM is used). Each release on GitHub has the script and its jars as
`instructive-<version>-<platform>.tar.gz`, with the native executable for `linux-x86_64`
(statically linked, so any distribution, glibc or musl), `linux-aarch64` (glibc 2.34 or
newer; on musl the JVM is used), `macos-x86_64` or `macos-aarch64` (macOS 11 or newer), and as
`instructive-<version>.tar.gz` without it, for a JVM anywhere: `tar -xzf` one and run
`instructive-<version>/bin/instructive`.

```
$ instructive jvms
10765   /usr/bin/java -XX:CompileCommand=dontinline,Busy::sum* -cp . Busy
$ instructive record 10765 --duration 30s --output busy.rec --detach
JVM 10765: recording to /tmp/busy.rec for 30 s...
JVM 10765: recorded /tmp/busy.rec and detached
Next: instructive hotspots /tmp/busy.rec
```

`hotspots` ranks the compiled methods by samples, applies every rule to the five hottest
(`--top N` for more or fewer) and gives one line per finding, with what it found and where,
as offsets from the method's first instruction. Under each method is its inferred IPC (see
[Finding low IPC](#finding-low-ipc)). Findings covering under 1% of a method's
samples are only counted (`--all-findings` lists them). The machine code itself isn't shown, so
the output stays short:

```
$ instructive hotspots busy.rec
Recording busy.rec
  OpenJDK 64-Bit Server VM 25+36-3489 (Java 25), Mac OS X aarch64, G1 GC, 8 CPUs
  3.0 s in 1 window(s); 276 samples of CPU time: 273 compiled (98.9%), 0 interpreted, 0 stub, 3 native, 0 unknown

Top 2 of 2 compiled methods by samples:

#1 Busy.sumList(Ljava/util/LinkedList;)J
   tier 4 (C2), compile id 52: 239 samples, 86.6% of all, 87.5% of compiled
   PointerChasing: loop +0xf4 (239 samples): pointer carried in x16 through 2 dependent load(s) per iteration (+0xf8 ldr, +0x114 ldr), 6 further dereference(s); 227 samples (95%) on the chase and what uses it

#2 Busy.sumChars(Ljava/lang/String;)I
   tier 4 (C2), compile id 53: 34 samples, 12.3% of all, 12.5% of compiled
   LongDependencyChain: loop +0x90: recurrence of 16 dependent instructions carried in x0 (+0x9c add, +0xa4 add, +0xac add, +0xb4 add, +0xbc add, +0xc4 add, ... (16 in all)); 34 of the loop's 34 samples on its 33 instructions
   MissedReductionVectorisation: loop +0x90 (34 samples): 16 elements of 1 byte(s) per iteration reduced one after another with add w into x0 (+0x9c add, +0xa4 add, +0xac add, +0xb4 add, ... (16 in all))

Rules:
  PointerChasing: each iteration loads the address the next one loads from (node = node.next): serialised on load latency, and on cache misses.
  ...
```

Only when a finding needs a closer look does `profile` list a method's instructions: by
default the sampled ones, `--range FROM-TO` for every instruction in a range of offsets
(such as a reported loop), `--all` for the whole method. The method is named by its rank
or by part of its name. Recordings made since format 1.1 name their CPU: `hotspots` says
which core's instruction costs it used, and `profile` shows each instruction's latency and
reciprocal throughput on it (see [Finding slow instructions](#finding-slow-instructions)).

```
$ instructive profile busy.rec 1
#1 Busy.sumList(Ljava/util/LinkedList;)J
  tier 4 (C2), compile id 52, 1000 bytes at 0x11495b9c0, 239 samples

  offset    instruction                     count        %
  +0x104    ldr w12, [x6, #0x8]               125   52.30%
  ...
  +0x11c    ldr w12, [x6, #0xc]                37   15.48%
  ...
```

`gantt` draws a method's hottest loop as a Gantt chart, an HTML page with one SVG:

```
$ instructive gantt busy.rec 2 -o sum-chars.html
```

Each instruction of one iteration is a row, and its bar starts in the cycle it could issue
in and is as wide as its latency, on a grid of cycles, using the latency index of the
recording's core. A bar's height is the number of 64-bit elements its widest register holds:
1 for scalars, 2 for xmm and NEON's 128-bit vectors, 4 for ymm, 8 for zmm, and for SVE's
`z` registers its vector length over 8 bytes. SVE code doesn't encode its length (the same
instructions run on 128- to 2048-bit vectors), but C2 compiles for one, `MaxVectorSize`,
which the agent records. For recordings without it, the length is inferred from C2's
constants: an unrolled loop accesses an array at offsets one vector apart (`add x12, x11,
#0x10`, `#0x30`, `#0x50`... before each `ld1d`: 32 bytes), and a loop that isn't unrolled
steps its index by one vector's elements (`add w11, w11, #0x4` scaled by 8: 32 bytes).
Failing both, it is 128 bits, SVE's minimum, with a warning. The page says which. Its colour is a heat scale of its samples. The model is
simple: instructions dispatch in order, as many micro-ops a cycle as the core's dispatch
width, and each starts once the registers it reads are ready and its kind's reciprocal
throughput allows, so no bar overlaps the bar of an instruction it reads a register from. An x86 instruction with a folded load (`vpmulld zmm0, zmm0, zmmword ptr [...]`) is drawn as two bars: a dashed one for the load, which waits only for its address, then the operation, which waits for the load and for every register it reads. A conditional branch waits for the instruction that set its flags, and the loop control that closes an iteration (the back-edge's branch, its compare and the induction variable's update) starts after the rest of the iteration, so each iteration ends with its branch, though a core runs that control early. Registers are renamed and the window is unbounded. So the copies of an
unrolled loop overlap, staggered by throughput: one a cycle at a reciprocal throughput of
1, three in a cycle at 0.33, one every three cycles at 3. Memory dependencies and flags
aren't modelled. Basic blocks have bold outlines, and bold arrows lead from each block to
the blocks it can go to next. Each block is drawn once: where a branch's arms join, the code
after them starts as if the hottest arm (the way in with most samples) had been taken, and
waits only for that arm's producers. Each arm's own blocks (those its siblings can't reach)
are in a dotted box, and an arm whose own code has no samples while its sibling was taken
(its own code has samples, or it goes straight to the join and the code from there has some,
as past the check that calls the nmethod entry barrier's `method_entry_barrier` only after a
GC has armed it) is greyed out as not taken, a stub called there too; the code after the join isn't, unless only greyed arms lead to it. A branch out of the loop is labelled with its target. Fine dashed curves lead from each instruction back to every instruction whose result it reads (and from a branch to the instruction that set its flags): data dependencies. A fainter dashed one, like the arms' boxes, is the back-edge from the loop's branch to its first instruction. A column beside the instructions names what the JVM put an instruction there for, where the analysis recognises it: a range or null check (and the compare before it), a value reloaded from or spilled to the stack inside a loop, the loop's counter, test and back-edge, a safepoint poll, the set-up of an inline cache; hovering a role explains it.

The rules' findings for the method are drawn in a "rules" column at the chart's far left.
Each finding with an instruction in the chart has a colour and a lane there: a key at the top
of the lane, and a strip in the lane beside each instruction the finding implicates, with a
faint band behind the instruction's text. Hovering a strip or key names the rule and
highlights all of the finding's instructions across the chart; clicking keeps them
highlighted until clicked again. Below the chart each finding is listed with its rule, what
it found and where (as `hotspots` prints it), and what the rule looks for; hovering and
clicking work there too. What
a finding implicates depends on its rule: a dependency chain's instructions, a pointer
chase's loads and what uses them, a failed check's branches, a megamorphic call and the
moves setting up its inline cache, an allocation's TLAB bump and initialisation, a barrier's
instructions, the slow instructions, and for low IPC every instruction on the hot region's
taken paths. Findings with nothing in the chart (another loop's) are listed as elsewhere in
the method. As in `hotspots`, findings covering under 1% of the method's samples are only
counted unless `--all-findings` is given.

`--loop OFFSET` picks another loop by its header,
`--method` draws the method from its entry (loops once each). With more than 16 taken
paths, the IPC is the hottest path's alone.

**Intrinsics are spliced in.** Much of what the JDK calls an intrinsic is a HotSpot stub
(`System.arraycopy` of an `int[]` calls `arrayof_jint_disjoint_arraycopy`, which on AArch64
calls `copy_byte_f` for the bulk of the copy), compiled code of its own that the compiled
method calls. The agent records the stubs' code and counts each sample in a stub at the
compiled call that reached it, keeping where in the stub it landed. Stubs are never hotspots
of their own: `hotspots` gives their samples at their callers' calls (`calls into StubRoutines
at +0xec: 176 samples there, in copy_byte_f 176`), and a sample in a stub whose caller the
agent couldn't find is counted as a stub sample and attributed to nothing. `gantt` splices each
stub into the chart at its call, as if inlined: the call continues at a copy of the stub's
code, the stub's returns continue after the call, and a stub called by a stub is spliced
into its copy in turn (3 deep at most). The samples taken in the stub for that call go to
the copy's instructions. Stubs aren't your code, so they start collapsed: each call into a
stub starts a basic block, and the stub shows as a box around the call labelled with its
name, the calls that reach it and its samples (`arrayof_jint_disjoint_arraycopy:
StubRoutines intrinsic called at +0xec, 153 samples`), with one bar over the cycles its code
takes. Clicking the label (or "expand all") shows the stub's code in its box, and a stub's
calls nest boxes inside it. A stub's rows are tinted and named by the stub and the offset in
it (`copy_byte_f+0x40`), and their tooltips give the calls that lead there. The chart is of
the method's own hottest loop:

```
$ instructive gantt copy.rec CopyRec.run -o copy.html
wrote copy.html: one iteration of the loop at +0x120 (34 blocks), with 6 StubRoutines stubs spliced in at their calls, 125 rows; ...
```

`--loop` takes a stub's offset too (`--loop copy_byte_f+0x20`: the copy with most samples,
if several calls reach it), which charts that loop in the stub. `--no-splice` leaves calls as
calls. The rules and `hotspots`' IPC still look at the method alone.

The agent commands:

| Command | What it does |
|---|---|
| `jvms` | lists the JVMs this user can attach to |
| `record PID -d 30s -o FILE [--detach] [--no-wait] [--window 60s] [--force]` | attaches if need be, samples for the duration and writes the recording; counts are reset after every window, so long recordings hold several. `--detach` has the agent detach itself once the file is written. `--no-wait` returns at once: the agent stops by itself |
| `status PID` | what the agent is doing, read from the JVM's system properties without loading it |
| `stop PID` | finishes a recording early |
| `detach PID` | stops sampling and releases everything the agent started |
| `attach PID` | loads the agent without sampling |

Each command that loads the agent is one dynamic attach, which on JDK 21 and later makes
the JVM print a warning about dynamically loaded agents (`-XX:+EnableDynamicAgentLoading`
silences it): `record --detach` is one, `record` then `detach` two. The recording file is
written by the JVM, so it must be somewhere the JVM can write, and the tool must run as the
JVM's user (or root on Linux), in the same container.

**Detaching** finishes any recording, stops the sampler's thread and timers, restores the
`SIGPROF` handler that was there before, disposes of the agent's JVMTI environment, unmaps
its native memory, deletes the extracted library and clears its system properties. The
agent's class loader is then unreachable, so the next full GC unloads its classes and the
library, and unmaps the recording. What can't be undone: the agent jar stays on the system
class path, with three small classes of its entry point loaded; the JVM keeps the attach listener thread
and, for each attach, a small JVMTI environment of its `instrument` library; and the
warnings it printed.

### From Java

Load the native library, either with the Java agent (`-javaagent:agent.jar`) or by
using `instructive.agent.Sampler` directly, which loads it on first use. Then:

```java
Sampler.start();                       // start CPU sampling
// ... run the workload ...
Sampler.stop();

// The k hottest compiled methods, hottest first.
Sampler.forEachHottestMethod(10, profile -> {
    // `profile` is a flyweight over live native memory, valid only inside this lambda.
    // Keep a snapshot if you need it afterwards.
    InstructionProfile snapshot = profile.snapshot();
    // name(), compLevel(), compileId(), address(), total(), count(offset), counts(),
    // machineCode(), hasMissingCounts(), classSignatureCode(), methodNameCode() ...
});

Sampler.forEachMethod(profile -> { /* every loaded compiled method */ });
Sampler.kindCounts();                  // samples in compiled code, the interpreter, stubs, native code
Sampler.resetCounts();                 // start a new window, e.g. once a minute
```

Per-instruction counts are 16 bits and saturate after about 11 minutes of samples on
a single instruction, so continuous profiling should reset regularly.

### Recording to a file

The tools don't need a live JVM: the agent can record what it sampled to a file, in the
format specified in [FORMAT.md](recording/FORMAT.md). It holds the JVM and OS it came
from, then for each window the sampled methods, their non-zero per-instruction counts and
their machine code. Nothing is disassembled or analysed in the profiled JVM, and each
window goes straight into the memory-mapped file rather than staying on the heap.

```java
ContinuousProfiler.start(Duration.ofMinutes(1), Path.of("profile.rec"));
// ... run the workload; each reset ends an epoch, written to profile-0.rec,
// profile-1.rec, ...
ContinuousProfiler.stop();             // writes the last epoch's file

Recording recording = RecordingReader.read(Path.of("profile-0.rec"));
for (Window window : recording.windows()) {
    for (MethodRecord method : window.methods()) {
        // name(), count(), compLevel(), compileId(), codeBegin(), code(),
        // pcOffsets() and counts(): the non-zero counters, by byte offset
    }
}
```

Each epoch, the window between two resets, gets a file of its own, numbered before the
extension, which is a complete recording: its own dictionary, and the code of every
method in it. Files are only ever created: one that exists already is skipped, never
overwritten or appended to. A file is only readable once finished, when its epoch ends:
the header and dictionary go first, and are written last. An attached agent records to
`recording=<file>` from its options, or by default to `instructive-<pid>.rec` in the
working directory (so `instructive-<pid>-0.rec`, ...), and finishes the last epoch's file
when the JVM shuts down. `Recorder` captures windows on whatever
schedule the caller chooses. `RecordingReader` and `RecordingWriter` are in the
`recording` module, which has no dependencies.

## How it works

- **Sampling:** a CPU-time timer delivers `SIGPROF` every 10 ms of CPU time: one POSIX
  timer per thread on Linux, and a process-wide `setitimer` on macOS. The signal
  handler takes the program counter from the signal context. A `SIGPROF` that isn't the
  agent's, such as another profiler's timer signal, is passed on to the handler that was
  registered before it, so the agent can run alongside another profiler. On Linux the
  agent's timers tag their signals, so the two never confuse each other's samples.
- **Tracking compiled code:** JVMTI `CompiledMethodLoad`/`CompiledMethodUnload` events
  keep a concurrent radix tree, keyed by code address, of every loaded compiled
  method. Its leaf records are 64 bytes each: the compile tier and id, a total sample
  count and where the method's per-PC counters are. The handler looks the PC up there,
  without locks or allocation. Freed records are reclaimed safely using epochs.
- **Virtual dispatch at the call site:** a call that has seen too many receiver types
  to inline goes through a vtable or itable stub, and a profiler usually shows the time
  spent there as a stub, with no way to tell which call it belongs to. The agent learns
  the stubs' addresses from JVMTI, and attributes a sample taken in one to the call
  instruction that reached it, in the calling method: the stub builds no frame, so the
  return address is still in the link register (or on top of the stack). The cost of the
  dispatch shows up where it was paid for, at the call in the user's code. A loop calling
  an interface method on four types of receiver: before, 2 of its 92 samples were in the
  loop and 19 in stubs; with the attribution, 21 of its samples are on the `bl`, and none
  are left in stubs. Samples in a C2I adapter, the code a compiled call goes through
  into an interpreted method, are attributed the same way, and the call is marked in
  the caller's record, so a call into the interpreter isn't mistaken for a megamorphic
  one (see [Finding calls into the interpreter](#finding-calls-into-the-interpreter)).
- **Counters only for sampled methods:** most compiled methods are never sampled, so a
  method's per-PC counters are claimed from a separate region on its first sample, by
  the signal handler, with a compare-and-swap, and all of them are released when
  `resetCounts()` starts a new window. Records and counters together come to about
  5-8% of the code cache's size on AArch64. If the region fills up, a method's total
  still counts, and `hasMissingCounts()` says its per-instruction counts are
  incomplete.
- **Names, once each:** a record doesn't hold its method's name. Each distinct class
  signature, method name and method signature is kept once, in a concurrent dictionary
  that numbers strings in the order it first sees them, and records hold the three
  codes. `name()` looks them up and formats `package.Class.name(signature)` only when
  asked, which is usually just for the hottest methods.
- **Zero-copy reads:** the records live in one native memory region that Java reads
  in place, through the `InstructionProfile` flyweight. Selecting the top k is a
  single pass with a bounded heap.
- **Machine code on demand:** `machineCode()` copies a method's code from the JVM's
  code cache, using layout information from HotSpot's VMStructs. It only does so
  after checking that the nmethod found there has exactly the profile's address, size
  and compile id.
- **Disassembly:** the `disassemble` module has AArch64 and x86-64 decoders, written in Java,
  whose output matches `llvm-objdump` (Intel syntax on x86-64). The x86-64 one covers
  the general purpose, x87, SSE, AVX and AVX-512 instructions; its vector instruction
  table is generated from LLVM. The command-line tool's `profile` uses them to print
  a recording's listings; the agent doesn't include them.

## Building

```
./gradlew build                  # builds everything and runs the tests
./gradlew :cli:dist              # the command-line tool, in cli/build/instructive
./gradlew :cli:distTar           # ... packed as cli/build/distributions/instructive-<version>.tar.gz
./gradlew :cli:dist -Pinstructive.nativeImage=true -Pinstructive.graalvmHome=<GraalVM 25>
                                 # ... with the analysis as a native executable for this machine
./gradlew :analyse:nativeImageTest -Pinstructive.graalvmHome=<GraalVM 25>   # MainTest run by it
./gradlew :cli:platformDistTars -Pinstructive.nativeImages=<dir>   # a tarball per <dir>/<platform>/instructive-analyse
scripts/test-linux.sh            # the same on Linux x86-64 and AArch64, in Docker
DISTRO=alpine JDK=17 scripts/test-linux.sh arm64   # musl, JDK 17, AArch64
NATIVE_IMAGE=out scripts/test-linux.sh arm64 :analyse:nativeImageTest   # the Linux native image, to out/linux-aarch64
```

`docker/fetch-graalvm.sh <dir>` downloads the GraalVM that CI builds native images with.

Requires JDK 17 or newer and a C++17 compiler. The native library is packaged into the
agent jar under `META-INF/native-libs/<os>-<arch>/`. CI tests on Ubuntu (glibc) and
Alpine (musl), on JDK 17, 21 and 25, on x86-64 and AArch64, and on macOS (Apple Silicon
and Intel) on JDK 25. It publishes a jar with the Linux libraries for all four
combinations of libc and architecture and the macOS libraries for both architectures
(built for macOS 11 and later).

### Releasing

The `agent`, `disassemble` and `analyse` jars are published to Maven Central as
`io.github.richardstartin:instructive-<module>`. The agent jar bundles the `recording`
module's classes and doesn't disassemble, so `instructive-agent` has no dependencies;
`instructive-recording` is published for `analyse`, which depends on it. The agent jar
must embed the four Linux libraries and the two macOS ones, built on their own platforms,
so a release is packaged from them (the macOS ones from `./gradlew :agent:nativeLibs` on a
Mac of each architecture, copied into `native`):

```
OUT=native JDK=17 scripts/test-linux.sh all :agent:nativeLibs               # glibc, both architectures
OUT=native JDK=17 DISTRO=alpine scripts/test-linux.sh all :agent:nativeLibs # musl
./gradlew releaseDryRun -Pinstructive.version=1.0.0 \
    -Pinstructive.buildNative=false -Pinstructive.nativeLibs=$PWD/native
./gradlew release -Pinstructive.version=1.0.0 \
    -Pinstructive.buildNative=false -Pinstructive.nativeLibs=$PWD/native
```

Both stage the modules into `build/release/staging`, check that each has its jar, sources,
javadoc, POM, checksums and signatures and that the agent jar embeds exactly
`linux-{x86_64,aarch64}`, `linux-musl-{x86_64,aarch64}` and `macos-{x86_64,aarch64}`, and zip them into
`build/release/instructive-<version>-bundle.zip`. Only `release` uploads the bundle to the
Central Portal. It waits until the bundle is validated, and the deployment is then
published from the Portal (`-Pinstructive.release.publishingType=AUTOMATIC` publishes it
straight away). The dry run accepts a snapshot version and a missing signing key, with
a warning. On a Mac, `-Pinstructive.release.nativePlatforms=macos-aarch64` lets it check a
jar holding only the host's library.

| Credential | Environment (or Gradle property) |
|---|---|
| Portal user token | `MAVEN_CENTRAL_USERNAME`, `MAVEN_CENTRAL_PASSWORD` (`mavenCentralUsername`, `mavenCentralPassword`) |
| Signing key, ASCII-armoured | `SIGNING_KEY`, `SIGNING_PASSWORD`, optionally `SIGNING_KEY_ID` (`signingKey`, `signingPassword`, `signingKeyId`) |

CI runs the dry run on every build, from libraries its test matrix built (one per
platform, from any of the three JDKs' jobs). To release, run the CI workflow by hand
(Actions, CI, Run workflow) with a version and "publish" ticked, with the secrets above
set in a `maven-central` environment. A `release-preflight` job starts at once and runs
`scripts/release-preflight.sh`, which checks, before anything is built: that the version
isn't a snapshot and its tag `v<version>` is free (or already on the commit, for a re-run);
that the signing key unlocks, signs, hasn't expired and has its public key on
keyserver.ubuntu.com or keys.openpgp.org, where Maven Central looks for it; and that the
Portal accepts the token and the version isn't published yet. It lists every problem it
finds, and runs locally with the same variables. After the tests, the `release` job checks
again, tags the commit `v<version>`, and uploads from the same libraries. It also creates a draft GitHub release, `v<version>`, holding the
command-line tool as `instructive-<version>.tar.gz` (the `instructive` script and all four
jars, as `./gradlew :cli:distTar` packs them) and as `instructive-<version>-<platform>.tar.gz`
for each of `linux-x86_64`, `linux-aarch64`, `macos-x86_64` and `macos-aarch64` (the same
with that platform's native image of the analysis, built and tested by the test jobs), each
with its SHA-256, for analysis without Maven: publish the draft once the Maven Central
deployment is published.

Instead of an in-memory key, `-Pinstructive.signing.gpg=true` signs with the `gpg`
command (`signing.gnupg.keyName`), and Gradle's `signing.keyId`/`signing.password`/
`signing.secretKeyRingFile` properties work too.

## Status and limitations


- **Platforms:** developed on macOS on Apple Silicon. Linux is tested on x86-64 and
  AArch64, with glibc and musl, in Docker (`scripts/test-linux.sh`), both locally and in
  CI. CI also tests macOS on Apple Silicon and Intel runners, on JDK 25. Locally on an Apple Silicon host the x86-64 runs are emulated; in CI they run on
  x86 hardware.
- **Disassembly** covers AArch64 (scalar; vector SIMD is only classified) and x86-64
  (APX, XOP and 3DNow! aren't decoded).
- **JDK versions:** 17, 21 and 25 are tested. The code cache layout comes from
  VMStructs, whose entries change between releases, and the reader handles the
  differences between these versions. On macOS, JDKs before 25 don't export the
  VMStructs symbols at all.
- **Interpreted code** is counted, but not attributed to methods.
- **Analysis rules** work on AArch64 and x86-64. They track registers, not memory or
  condition flags. Their x86-64 listings were recorded under Rosetta on an Apple M2
  (SSE4.2, no AVX), so the sample shares the thresholds were calibrated with are from
  emulated x86 there.

## License

Licensed under the [Apache License, Version 2.0](LICENSE).
