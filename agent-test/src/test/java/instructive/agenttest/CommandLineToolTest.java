package instructive.agenttest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The command-line tool ({@code cli/bin/instructive}, as {@code :cli:dist} lays it out)
 * attached to a JVM started without the agent ({@link CliTarget}): it records, finds the
 * hot loop's pointer chase, and detaches, after which nothing of the agent is left
 * running in the JVM, and its classes and library are unloaded by the next full GC.
 */
class CommandLineToolTest {
    private static final Path TOOL = Path.of(System.getProperty("instructive.cli"), "bin", "instructive");
    private static final String METHOD = "instructive.agenttest.CliTarget.sum(Ljava/util/List;)J";
    private static final String CLEAN = "threads=[] properties=[]";

    @TempDir
    Path directory;

    private Process target;
    private BufferedReader targetOut;
    private Writer targetIn;

    @BeforeEach
    void startTarget() throws IOException {
        target = new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-XX:CompileCommand=quiet",
                        "-XX:CompileCommand=dontinline,instructive.agenttest.CliTarget::sum",
                        "-cp",
                        System.getProperty("java.class.path"),
                        CliTarget.class.getName())
                .redirectError(directory.resolve("target.err").toFile())
                .start();
        targetOut = new BufferedReader(new InputStreamReader(target.getInputStream(), StandardCharsets.UTF_8));
        targetIn = new OutputStreamWriter(target.getOutputStream(), StandardCharsets.UTF_8);
        String ready = targetOut.readLine();
        assertTrue(ready != null && ready.startsWith("ready"), "target didn't start: " + ready);
    }

    @AfterEach
    void stopTarget() throws InterruptedException {
        target.destroy();
        target.waitFor(10, TimeUnit.SECONDS);
    }

    @Test
    void recordsAnalysesAndDetaches() throws Exception {
        String before = ask("check");
        assertTrue(before.startsWith(CLEAN), before);
        String pid = Long.toString(target.pid());
        assertTrue(tool(0, "status", pid).contains("agent not attached"));

        Path recording = directory.resolve("chase.rec");
        String recorded = tool(0, "record", pid, "--duration", "3s", "--output", recording.toString());
        assertTrue(recorded.contains("finished: 1 window(s)"), recorded);
        assertTrue(tool(0, "status", pid).contains("finished"));
        // Stopped but attached: the handler stays installed until detached.
        String attached = ask("check");
        assertTrue(attached.contains("instructive.agent.state"), attached);
        assertTrue(!attached.contains("sigprof=default"), attached);

        String hotspots = tool(0, "hotspots", recording.toString());
        assertTrue(hotspots.contains("#1 " + METHOD), hotspots);
        assertTrue(hotspots.contains("PointerChasing: loop +0x"), hotspots);
        String listing = tool(0, "profile", recording.toString(), "CliTarget.sum");
        assertTrue(listing.startsWith("#1 " + METHOD), listing);
        assertTrue(listing.contains("%"), listing);
        // An option first reaches the analysis, not the script's own parser.
        assertTrue(tool(0, "hotspots", "--help").contains("profile <recording>"));

        assertTrue(tool(0, "detach", pid).contains("detached"));
        assertDetached(before);
        assertTrue(tool(0, "status", pid).contains("agent not attached"));

        // Attached again, recording and detaching in one go.
        Path again = directory.resolve("again.rec");
        String once = tool(0, "record", pid, "-d", "2s", "-o", again.toString(), "--detach");
        assertTrue(once.contains("and detached"), once);
        assertDetached(before);
        assertTrue(tool(0, "hotspots", again.toString(), "--top", "1").contains("#1 " + METHOD));

        // The agent's classes are unloaded with its class loader, and the library with them.
        long unloaded = unloaded(ask("gc"));
        assertTrue(unloaded >= 10, "agent classes unloaded by a full GC: " + unloaded);
    }

    @Test
    void refusedMemoryEventPreservesTheFileAndDetaches() throws Exception {
        String before = ask("check");
        String pid = Long.toString(target.pid());
        Path file = Files.writeString(directory.resolve("existing.rec"), "previous recording");
        // Too large for PEBS and IBS, unsupported by SPE. No access to a PMU is needed.
        String refused = tool(1, "record", pid, "-d", "1s", "-o", file.toString(), "--force",
                "--mem", "-t", "load", "--ldlat", "2147483647");
        assertTrue(refused.contains("agent: record:"), refused);
        assertEquals("previous recording", Files.readString(file));
        assertDetached(before);
    }

    @Test
    void stopsEarlyAndRefusesToOverwrite() throws Exception {
        String pid = Long.toString(target.pid());
        Path recording = directory.resolve("early.rec");
        String started = tool(0, "record", pid, "-d", "10m", "-o", recording.toString(), "--no-wait");
        assertTrue(started.contains("recording to"), started);
        assertTrue(tool(0, "status", pid).contains("s left"));
        String stopped = tool(0, "stop", pid);
        assertTrue(stopped.contains("finished"), stopped);
        assertTrue(Files.size(recording) > 0);
        assertTrue(tool(1, "record", pid, "-d", "1s", "-o", recording.toString()).contains("exists"));
        assertTrue(tool(0, "detach", pid).contains("detached"));
        assertTrue(ask("check").startsWith(CLEAN));
    }

    private void assertDetached(String before) throws IOException {
        String after = ask("check");
        // On Linux the SIGPROF disposition is back to what it was; elsewhere it's unknown.
        assertEquals(before, after, "the agent left something running");
    }

    private static long unloaded(String line) {
        assertTrue(line.startsWith("unloaded="), line);
        return Long.parseLong(line.substring("unloaded=".length()));
    }

    private String ask(String command) throws IOException {
        targetIn.write(command + "\n");
        targetIn.flush();
        String answer = targetOut.readLine();
        assertTrue(answer != null, "the target exited: " + Files.readString(directory.resolve("target.err")));
        return answer;
    }

    // Runs the tool, expecting `status`; returns its output, standard error included.
    private String tool(int status, String... args) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of("python3", TOOL.toString()));
        command.addAll(List.of(args));
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().put("JAVA_HOME", System.getProperty("java.home"));
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(process.waitFor(2, TimeUnit.MINUTES), "timed out: " + command);
        assertEquals(status, process.exitValue(), String.join(" ", command) + ":\n" + output);
        return output;
    }
}
