package instructive.agent;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The commands the command-line tool sends to an attached agent, run in the agent's
 * class loader by {@link InstructiveAgent#agentmain}. Each attach of the agent jar
 * carries one command and its options as the agent's arguments, a comma-separated
 * list beginning with the command:
 *
 * <ul>
 *   <li>{@code attach}: loads the native library (replaying the code already compiled)
 *       without sampling.
 *   <li>{@code record,duration=<ms>,window=<ms>,overwrite=<bool>,detach=<bool>,file=<path>}:
 *       records for {@code duration} milliseconds to {@code file} (an absolute path, which
 *       must not exist unless {@code overwrite} is true), one window every {@code window}
 *       milliseconds (by default one minute), and then stops by itself, and with
 *       {@code detach} detaches too ({@link RecordingSession}). {@code file} comes last and
 *       takes the rest of the arguments, so a path may contain commas.
 *   <li>{@code stop}: finishes the recording now, if one is being made.
 *   <li>{@code detach}: finishes any recording, stops sampling and destroys the native
 *       sampler ({@link Sampler#dispose()}), and removes every property below;
 *       {@link InstructiveAgent} then drops this class loader.
 * </ul>
 *
 * <p>Nothing is ever thrown back at the JVM or printed: the outcome is published as
 * system properties, which the tool reads with the attach mechanism's
 * {@code properties} command: {@link #STATE} ({@link #IDLE}, {@link #RECORDING},
 * {@link #FINISHED} or {@link #FAILED}), the recording's {@link #FILE}, when it
 * {@link #STARTED} and {@link #ENDS}, what it wrote when finished ({@link #WINDOWS},
 * {@link #SAMPLES}, {@link #COMPILED_SAMPLES}), and the last command's {@link #ERROR}.
 */
public final class AgentControl {
    static final String PREFIX = "instructive.agent.";
    static final String STATE = PREFIX + "state";
    static final String FILE = PREFIX + "file";
    static final String STARTED = PREFIX + "started";
    static final String ENDS = PREFIX + "ends";
    static final String WINDOWS = PREFIX + "windows";
    static final String SAMPLES = PREFIX + "samples";
    static final String COMPILED_SAMPLES = PREFIX + "compiledSamples";
    static final String ERROR = PREFIX + "error";

    static final String IDLE = "idle";
    static final String RECORDING = "recording";
    static final String FINISHED = "finished";
    static final String FAILED = "failed";

    static final Duration DEFAULT_WINDOW = Duration.ofMinutes(1);

    private AgentControl() {}

    /**
     * Runs {@code command} with {@code options} (the arguments after the command), and
     * publishes its outcome; returns {@code false} if it failed, with the reason in
     * {@link #ERROR}.
     */
    public static synchronized boolean execute(String command, String options) {
        publish(ERROR, null);
        try {
            switch (command) {
                case "attach" -> attach();
                case "events" -> {
                    attach();
                    publish(PREFIX + "events", MemorySession.probe());
                }
                case "record" -> record(parse(options));
                case "stop" -> RecordingSession.finish();
                case "detach" -> detach();
                default -> throw new IllegalArgumentException("unknown command: " + command);
            }
            return true;
        } catch (Exception | LinkageError e) {
            publish(ERROR, command + ": " + describe(e));
            return false;
        }
    }

    // The message, or the exception and its causes where it has none of its own.
    private static String describe(Throwable e) {
        if (e.getMessage() != null && e.getCause() == null) {
            return e.getMessage();
        }
        StringBuilder description = new StringBuilder(e.toString());
        for (Throwable cause = e.getCause(); cause != null && cause != cause.getCause(); cause = cause.getCause()) {
            description.append(", caused by ").append(cause);
        }
        return description.toString();
    }

    private static void attach() {
        // Loads the library, which starts tracking compiled code.
        Sampler.isRunning();
        if (System.getProperty(STATE) == null) {
            publish(STATE, IDLE);
        }
    }

    private static void record(Map<String, String> options) throws Exception {
        attach();
        if (ContinuousProfiler.isRunning()) {
            throw new IllegalStateException("the agent is profiling continuously (attached without a command)");
        }
        String file = options.get("file");
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("no file to record to");
        }
        Path path = Path.of(file);
        if (!path.isAbsolute()) {
            throw new IllegalArgumentException("the file must be an absolute path: " + file);
        }
        Duration duration = millis(options, "duration", null);
        Duration window = millis(options, "window", DEFAULT_WINDOW);
        RecordingSession.start(path, duration, window, Boolean.parseBoolean(options.get("overwrite")),
                Boolean.parseBoolean(options.get("detach")), options);
    }

    private static Duration millis(Map<String, String> options, String name, Duration fallback) {
        String value = options.get(name);
        if (value == null) {
            if (fallback == null) {
                throw new IllegalArgumentException("no " + name);
            }
            return fallback;
        }
        try {
            return Duration.ofMillis(Long.parseLong(value));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(name + " must be a number of milliseconds: " + value);
        }
    }

    // Leaves nothing of the agent running in the JVM: no threads, no signal handler, no
    // JVMTI environment, no native storage, no properties. The classes stay until the
    // class loader is collected.
    private static void detach() throws InterruptedException {
        try {
            RecordingSession.shutdown();
            ContinuousProfiler.stop();
        } finally {
            Sampler.dispose();
            List<String> ours = new ArrayList<>();
            for (String name : System.getProperties().stringPropertyNames()) {
                if (name.startsWith(PREFIX)) {
                    ours.add(name);
                }
            }
            ours.forEach(System::clearProperty);
        }
    }

    // "a=1,b=2,file=/x,y" -> {a=1, b=2, file=/x,y}: file takes the rest.
    static Map<String, String> parse(String options) {
        Map<String, String> parsed = new LinkedHashMap<>();
        if (options == null) {
            return parsed;
        }
        int start = 0;
        while (start < options.length()) {
            if (options.startsWith("file=", start)) {
                parsed.put("file", options.substring(start + "file=".length()));
                break;
            }
            int comma = options.indexOf(',', start);
            String option = options.substring(start, comma < 0 ? options.length() : comma).trim();
            int equals = option.indexOf('=');
            if (!option.isEmpty()) {
                parsed.put(equals < 0 ? option : option.substring(0, equals), equals < 0 ? "" : option.substring(equals + 1));
            }
            if (comma < 0) {
                break;
            }
            start = comma + 1;
        }
        return parsed;
    }

    // Sets a property, or clears it if the value is null.
    static void publish(String name, String value) {
        if (value == null) {
            System.clearProperty(name);
        } else {
            System.setProperty(name, value);
        }
    }
}
