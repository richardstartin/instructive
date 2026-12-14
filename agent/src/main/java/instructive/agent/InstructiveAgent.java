package instructive.agent;

import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Set;

/** Java agent entry points. */
public final class InstructiveAgent {
    // The loader holding the attached agent's classes, and with them the native library;
    // kept reachable, or it could be collected, unloading the library and its sampler.
    private static AgentClassLoader classLoader;

    // Finishes continuous profiling's recording when the JVM exits; null without one.
    private static Thread recordingHook;

    // The commands AgentControl runs; any other first argument means continuous profiling.
    private static final Set<String> COMMANDS = Set.of("attach", "record", "stop", "detach", "events");

    private static final String AGENT_CONTROL = "instructive.agent.AgentControl";

    private InstructiveAgent() {}

    /**
     * Loads the native library into the system class loader, where the application's
     * classes, including any that use {@link Sampler}, can reach it.
     */
    public static void premain(String args, Instrumentation instrumentation) {
        NativeLibraryLoader.load();
    }

    /**
     * Runs a command from the command-line tool if {@code args} starts with one
     * ({@code attach}, {@code record}, {@code stop}, {@code detach}; see
     * {@link AgentControl}), else starts continuous profiling.
     *
     * <p>Continuous profiling creates an {@link AgentClassLoader} and bootstraps the
     * sampler in it: its {@link ContinuousProfiler} is started, which loads the native
     * library through the loader, starts sampling and resets the counts once a minute.
     * Does nothing if the agent was already attached, or the library loaded by the
     * system class loader. Each window is recorded to a file, memory-mapped, which is
     * finished when the JVM shuts down: the file named by the {@code recording=<file>}
     * option ({@code args} is a comma-separated list of options), or by default
     * {@code instructive-<pid>.rec} in the working directory.
     *
     * <p>A command runs in the same kind of class loader, created by the first command
     * if continuous profiling didn't create it, and publishes its outcome as system
     * properties rather than throwing. {@code detach} leaves the loader unreachable, so
     * the next command attaches afresh.
     */
    public static synchronized void agentmain(String args, Instrumentation instrumentation) {
        String command = command(args);
        if (command != null) {
            control(command, args.substring(Math.min(args.length(), command.length() + 1)));
            return;
        }
        if (classLoader != null || NativeLibraryLoader.isLoaded()) {
            return;
        }
        Path recording = recordingFile(args, ProcessHandle.current().pid());
        AgentClassLoader loader = AgentClassLoader.forAgentJar();
        try {
            Class<?> profiler = Class.forName(ContinuousProfiler.class.getName(), true, loader);
            Object period = profiler.getField("DEFAULT_RESET_PERIOD").get(null);
            profiler.getMethod("start", Duration.class, Path.class).invoke(null, period, recording);
            Method stop = profiler.getMethod("stop");
            recordingHook = new Thread(() -> stopRecording(stop, recording), "instructive-recording");
            Runtime.getRuntime().addShutdownHook(recordingHook);
        } catch (InvocationTargetException e) {
            throw new IllegalStateException("Failed to start the sampler", e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("The agent jar has no usable " + ContinuousProfiler.class.getName(), e);
        }
        classLoader = loader;
    }

    // The command args start with, or null.
    static String command(String args) {
        if (args == null) {
            return null;
        }
        int comma = args.indexOf(',');
        String first = (comma < 0 ? args : args.substring(0, comma)).trim();
        return COMMANDS.contains(first) ? first : null;
    }

    private static void control(String command, String options) {
        if (NativeLibraryLoader.isLoaded()) {
            System.setProperty(AgentControl.ERROR, command + ": the agent was loaded with -javaagent, "
                    + "which can't be controlled by attaching");
            return;
        }
        if (classLoader == null) {
            if (command.equals("detach") || command.equals("stop")) {
                return;
            }
            try {
                classLoader = AgentClassLoader.forAgentJar();
            } catch (RuntimeException | LinkageError e) {
                // Thrown back at the JVM it would be printed on its standard error.
                System.setProperty(AgentControl.ERROR, command + ": can't create the agent's class loader: " + e);
                return;
            }
        }
        AgentClassLoader loader = classLoader;
        boolean succeeded = execute(loader, command, options);
        // A detached agent's loader is let go; so is one whose first command couldn't
        // even load the library, which has no state to keep.
        if (command.equals("detach") || (!succeeded && !libraryLoaded(loader))) {
            release(loader);
        }
    }

    /**
     * Detaches the agent attached in {@code loader}, if it still is: for the agent to call
     * from its own class loader once a recording that was asked to detach has finished.
     */
    public static synchronized void detach(ClassLoader loader) {
        if (loader != null && loader == classLoader) {
            execute(classLoader, "detach", "");
            release(classLoader);
        }
    }

    private static boolean execute(ClassLoader loader, String command, String options) {
        try {
            // By name: AgentControl.class would load it in this class's loader too.
            Class<?> control = Class.forName(AGENT_CONTROL, true, loader);
            return (Boolean) control.getMethod("execute", String.class, String.class).invoke(null, command, options);
        } catch (InvocationTargetException e) {
            System.setProperty(AgentControl.ERROR, command + ": " + e.getCause());
        } catch (ReflectiveOperationException | LinkageError e) {
            System.setProperty(AgentControl.ERROR, command + ": the agent jar has no usable " + AGENT_CONTROL + ": " + e);
        }
        return false;
    }

    private static boolean libraryLoaded(AgentClassLoader loader) {
        return loader.extractedLibrary() != null;
    }

    // Lets go of a detached agent's class loader: nothing refers to it once this returns,
    // so it and the library can be unloaded by the next collection that unloads classes.
    private static void release(AgentClassLoader loader) {
        if (recordingHook != null) {
            try {
                Runtime.getRuntime().removeShutdownHook(recordingHook);
            } catch (IllegalStateException shuttingDown) {
                // The hook is running or has run.
            }
            recordingHook = null;
        }
        NativeLibraryLoader.released(loader);
        Path library = loader.extractedLibrary();
        if (library != null) {
            try {
                // Mapped until unloaded, which deleting the file doesn't affect.
                Files.deleteIfExists(library);
            } catch (IOException e) {
                // Deleted on exit instead.
            }
        }
        classLoader = null;
    }

    // The file named by a recording=<file> option, else instructive-<pid>.rec.
    static Path recordingFile(String args, long pid) {
        Path file = Path.of("instructive-" + pid + ".rec");
        if (args == null) {
            return file;
        }
        for (String option : args.split(",")) {
            String trimmed = option.trim();
            if (trimmed.startsWith("recording=") && trimmed.length() > "recording=".length()) {
                file = Path.of(trimmed.substring("recording=".length()));
            }
        }
        return file;
    }

    private static void stopRecording(Method stop, Path recording) {
        try {
            stop.invoke(null);
        } catch (InvocationTargetException e) {
            System.err.println("instructive: failed to write the recording to " + recording + ": " + e.getCause());
        } catch (ReflectiveOperationException e) {
            System.err.println("instructive: failed to stop the profiler: " + e);
        }
    }

    /** The class loader the attached agent's classes were loaded by, or null if not attached. */
    static synchronized ClassLoader classLoader() {
        return classLoader;
    }
}
