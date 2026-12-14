package instructive.agent;

import instructive.recording.Window;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * One recording of a fixed length, as the command-line tool asks for one through
 * {@link AgentControl}: sampling starts, the counts are reset, and every {@code window}
 * the window is written to the file and the counts reset again (so no counter nears
 * saturation), until {@code duration} has passed or {@link #finish()} is called. Then
 * sampling stops, the last window is written and the file finished, a complete
 * recording with one window per period. Asked to, the agent then detaches itself
 * ({@link InstructiveAgent#detach(ClassLoader)}), so recording and detaching take one
 * attach of the agent, not two: on JDK 21 and later each attach prints a warning.
 *
 * <p>Its progress is published as system properties ({@link AgentControl#STATE} and the
 * others), which the tool reads through the attach mechanism without loading anything.
 */
final class RecordingSession {
    private static final Object LOCK = new Object();

    // While recording: the recorder, the thread ending each window, and the file.
    private static Recorder recorder;
    private static MemorySession memory;
    private static ScheduledThreadPoolExecutor executor;
    private static Path file;
    // Whether to detach once the recording's time is up.
    private static boolean detachWhenFinished;
    // The thread ending the windows, which mustn't wait for itself to end.
    private static volatile Thread recordingThread;
    // The executor of the last recording, which may still be finishing its last task.
    private static ScheduledThreadPoolExecutor lastExecutor;
    // What the recording has written so far, and its first failure.
    private static long windows;
    private static long samples;
    private static long compiledSamples;
    private static String failure;

    private RecordingSession() {}

    /**
     * Starts recording to {@code file}, which must not exist unless {@code overwrite}.
     *
     * @throws IllegalStateException if a recording is already being made, or sampling
     *     couldn't start
     * @throws IOException if the file couldn't be created
     */
    static void start(Path file, Duration duration, Duration window, boolean overwrite, boolean detach,
                      Map<String, String> options) throws IOException {
        if (duration.isNegative() || duration.isZero() || window.isNegative() || window.isZero()) {
            throw new IllegalArgumentException("duration and window must be positive: " + duration + ", " + window);
        }
        synchronized (LOCK) {
            if (recorder != null) {
                throw new IllegalStateException("already recording to " + RecordingSession.file);
            }
            var environment = Recorder.currentEnvironment();
            Recorder started = null;
            try {
                // Refuse an unavailable PMU before --force can truncate an existing recording.
                if (options.containsKey("mem")) {
                    memory = new MemorySession(options, environment.cpu());
                }
                started = new Recorder(file, overwrite, environment);
                Sampler.start();
            } catch (IOException | RuntimeException e) {
                if (memory != null) {
                    MemorySession.close0();
                    memory = null;
                }
                if (started != null) {
                    started.close();
                    Files.deleteIfExists(file);
                }
                throw e;
            }
            // Counts from before starting don't belong to the first window.
            Sampler.resetCounts();
            ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1, task -> {
                Thread thread = new Thread(task, "instructive-recording");
                thread.setDaemon(true);
                recordingThread = thread;
                return thread;
            });
            scheduler.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
            scheduler.setRemoveOnCancelPolicy(true);
            if (memory != null) {
                scheduler.scheduleWithFixedDelay(RecordingSession::drainMemory, 20, 20, TimeUnit.MILLISECONDS);
            }
            long windowNanos = window.toNanos();
            if (windowNanos < duration.toNanos()) {
                scheduler.scheduleAtFixedRate(RecordingSession::endWindow, windowNanos, windowNanos, TimeUnit.NANOSECONDS);
            }
            scheduler.schedule(RecordingSession::finishQuietly, duration.toNanos(), TimeUnit.NANOSECONDS);
            recorder = started;
            executor = scheduler;
            RecordingSession.file = file;
            detachWhenFinished = detach;
            lastExecutor = scheduler;
            windows = 0;
            samples = 0;
            compiledSamples = 0;
            failure = null;
            long now = System.currentTimeMillis();
            AgentControl.publish(AgentControl.FILE, file.toString());
            AgentControl.publish(AgentControl.STARTED, Long.toString(now));
            AgentControl.publish(AgentControl.ENDS, Long.toString(now + duration.toMillis()));
            AgentControl.publish(AgentControl.WINDOWS, null);
            AgentControl.publish(AgentControl.SAMPLES, null);
            AgentControl.publish(AgentControl.COMPILED_SAMPLES, null);
            AgentControl.publish(AgentControl.STATE, AgentControl.RECORDING);
        }
    }

    static boolean isRecording() {
        synchronized (LOCK) {
            return recorder != null;
        }
    }

    // Writes the window that has just ended and starts the next.
    private static void endWindow() {
        synchronized (LOCK) {
            if (recorder == null) {
                return;
            }
            try {
                capture();
            } finally {
                Sampler.resetCounts();
            }
        }
    }

    private static void drainMemory() {
        synchronized (LOCK) {
            drainMemory(false);
        }
    }

    // Keep the CPU stream and the earlier memory batches usable after a failed drain.
    private static void drainMemory(boolean stop) {
        if (memory == null) {
            return;
        }
        try {
            recorder.drain(memory, stop);
        } catch (IOException | RuntimeException e) {
            if (failure == null) {
                failure = "memory drain failed: " + e;
            }
            memory.abort();
        }
    }

    private static void capture() {
        try {
            // Even after a failed drain, earlier batches can still need their JIT code.
            Window window = recorder.capture(memory);
            windows++;
            samples += window.compiled() + window.interpreted() + window.stub() + window.nativeCode() + window.unknown();
            compiledSamples += window.compiled();
        } catch (IOException | RuntimeException e) {
            if (failure == null) {
                failure = "failed to write a window: " + e;
            }
        }
    }

    // The recording's time is up. An exception escaping a scheduled task would be lost.
    private static void finishQuietly() {
        boolean detach;
        synchronized (LOCK) {
            detach = detachWhenFinished && recorder != null;
        }
        try {
            finish();
        } catch (RuntimeException e) {
            // Published as the recording's failure.
        }
        if (detach) {
            InstructiveAgent.detach(RecordingSession.class.getClassLoader());
        }
    }

    /**
     * Stops sampling, writes the last window and finishes the file; returns
     * {@code false} if nothing was being recorded. The outcome is published:
     * {@link AgentControl#FINISHED}, or {@link AgentControl#FAILED} with the error.
     */
    static boolean finish() {
        ScheduledThreadPoolExecutor stopping;
        synchronized (LOCK) {
            if (recorder == null) {
                return false;
            }
            try {
                Sampler.stop();
                drainMemory(true);
                capture();
                if (memory != null) {
                    recorder.finishMemory(memory);
                }
            } catch (IOException | RuntimeException e) {
                if (failure == null) {
                    failure = "failed to finish sampling: " + e;
                }
            } finally {
                try {
                    if (memory != null) {
                        MemorySession.close0();
                        memory = null;
                    }
                    recorder.close();
                } catch (IOException | RuntimeException e) {
                    if (failure == null) {
                        failure = "failed to finish " + file + ": " + e;
                    }
                }
                recorder = null;
                stopping = executor;
                executor = null;
                AgentControl.publish(AgentControl.WINDOWS, Long.toString(windows));
                AgentControl.publish(AgentControl.SAMPLES, Long.toString(samples));
                AgentControl.publish(AgentControl.COMPILED_SAMPLES, Long.toString(compiledSamples));
                AgentControl.publish(AgentControl.ERROR, failure);
                AgentControl.publish(AgentControl.STATE, failure == null ? AgentControl.FINISHED : AgentControl.FAILED);
            }
        }
        // Cancels the deadline or the next window; the thread ends after the task it is
        // running, which may be this one.
        stopping.shutdown();
        return true;
    }

    /**
     * Finishes any recording and waits for its thread to end, unless called on it (it
     * ends when its task returns), so nothing of this class loader keeps running.
     */
    static void shutdown() throws InterruptedException {
        finish();
        ScheduledThreadPoolExecutor last;
        synchronized (LOCK) {
            last = lastExecutor;
            lastExecutor = null;
        }
        if (last != null) {
            last.shutdown();
            if (Thread.currentThread() != recordingThread) {
                last.awaitTermination(1, TimeUnit.MINUTES);
            }
        }
    }
}
