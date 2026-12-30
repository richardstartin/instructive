package instructive.analyse.report;

import static org.junit.jupiter.api.Assertions.assertEquals;

import instructive.disassemble.Instruction;
import instructive.disassemble.aarch64.Aarch64Disassembler;
import instructive.recording.MethodRecord;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Every rule on the same kernels compiled by C2 with and without SVE (JDK 25 under
 * qemu-user with 256-bit SVE2, -XX:UseSVE=2 and -XX:UseSVE=0; recorded by
 * disassemble/tools/aarch64/RuleKernels.java). Vectorised with SVE, a loop must give the same
 * findings as vectorised with Advanced SIMD, and a loop left scalar the same as before.
 * The samples come from emulation, so they show where code runs, not what it costs.
 */
class SveListingsTest {
    private static final long BASE = 0x10_0000;
    private static final Pattern SVE_REGISTER = Pattern.compile("\\bz\\d+\\.");

    static Stream<Arguments> kernels() {
        return Stream.of(
                Arguments.of("add", true, Set.of()),
                Arguments.of("daxpy", true, Set.of()),
                Arguments.of("intersect", true, Set.of()),
                Arguments.of("select", true, Set.of()),
                // Offsets C2 can't prove don't alias: scalar either way.
                Arguments.of("daxpyWithOffsets", false, Set.of("MissedVectorisation")),
                // An uninlined call in the condition: scalar, with range checks, either way, and
                // the arrays kept in stack slots across the call, reloaded each iteration.
                Arguments.of("addWithCallInCondition", false, Set.of("FailedCheck", "NotUnrolledLoop", "StackSpill")));
    }

    @ParameterizedTest
    @MethodSource("kernels")
    void rulesAgreeWithAndWithoutSve(String kernel, boolean vectorised, Set<String> expected) {
        Analysis analysis = Analysis.forArchitecture("aarch64");
        MethodRecord neon = method(kernel + "-usesve0.tsv");
        MethodRecord sve = method(kernel + "-usesve2.tsv");
        List<Instruction> sveCode = new Aarch64Disassembler().decodeAll(sve.code(), BASE);
        long sveInstructions = sveCode.stream().filter(i -> SVE_REGISTER.matcher(i.operands()).find()).count();
        assertEquals(vectorised, sveInstructions > 0, kernel + ": " + sveInstructions + " SVE instructions");
        assertEquals(expected, rules(analysis.apply(neon)), kernel + " without SVE");
        assertEquals(expected, rules(analysis.apply(sve)), kernel + " with SVE");
        if (!vectorised) {
            // The same scalar code either way, so the same inferred IPC.
            assertEquals(analysis.analyse(neon).ipc().orElseThrow().hottest().ipc(), analysis.analyse(sve).ipc().orElseThrow().hottest().ipc(),
                    kernel);
        }
    }

    // LowIpc isn't compared: it is a cost, and a loop's costs differ between SVE and Advanced
    // SIMD code. On neoverse-n1 add's loop is inferred at 1.48 instructions a cycle with
    // Advanced SIMD, whose q-register loads and stores LLVM's model counts as 2 and 4
    // micro-ops, so 3-wide dispatch bounds it, and at 3.00 with SVE.
    private static Set<String> rules(List<Analysis.Finding> findings) {
        Set<String> rules = new TreeSet<>();
        findings.forEach(finding -> rules.add(finding.rule()));
        rules.remove("LowIpc");
        return rules;
    }

    // A listing as a recorded method at BASE, with its samples.
    private static MethodRecord method(String listing) {
        String resource = "/instructive/analyse/sve/" + listing;
        List<String> bytes = new ArrayList<>();
        List<int[]> counted = new ArrayList<>();
        long total = 0;
        int offset = 0;
        try (InputStream in = SveListingsTest.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalArgumentException("no resource " + resource);
            }
            for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                String[] columns = line.split("\t");
                bytes.add(columns[0]);
                int count = Integer.parseInt(columns[1]);
                if (count > 0) {
                    counted.add(new int[] {offset, count});
                    total += count;
                }
                offset += columns[0].split(" ").length;
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        byte[] code = HexFormat.ofDelimiter(" ").parseHex(String.join(" ", bytes));
        return new MethodRecord(code.length, BASE, total, 1, 0x80, code.length, 4, "LRuleKernels;", listing, "()V", false,
                counted.stream().mapToInt(pair -> pair[0]).toArray(), counted.stream().mapToInt(pair -> pair[1]).toArray(),
                code);
    }
}
