package lab.bootstrap;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Spawns isolated laboratory child processes with monotonic deadlines and full descendant process-tree teardown.
 * Implements the SR-LAB deadline policy (60 s readiness, 15 s effect, protocol timeout + 5 s, 10 s stop).
 */
public final class ProcessLauncher {
    /** Monotonic deadline for child process readiness (60 seconds). */
    public static final Duration READINESS_DEADLINE = Duration.ofSeconds(60);

    /** Monotonic deadline for ordinary behavioral effects (15 seconds). */
    public static final Duration EFFECT_DEADLINE = Duration.ofSeconds(15);

    /** Monotonic deadline for graceful peer shutdown before forced tree kill (10 seconds). */
    public static final Duration STOP_DEADLINE = Duration.ofSeconds(10);

    /** Prevents instantiation of this utility class. */
    private ProcessLauncher() {}

    /**
     * Computes the SR-LAB monotonic deadline for a deliberate protocol timeout case ({@code protocolTimeout + 5 s}).
     *
     * @param protocolTimeout protocol-specified timeout duration
     * @return monotonic wait deadline
     */
    public static Duration protocolTimeoutDeadline(Duration protocolTimeout) {
        if (protocolTimeout == null || protocolTimeout.isNegative()) {
            throw new IllegalArgumentException("protocolTimeout must be non-negative");
        }
        return protocolTimeout.plusSeconds(5);
    }

    /**
     * Immutable launch specification for an isolated laboratory child process.
     *
     * @param command full argv command line
     * @param workingDirectory private working directory
     * @param environment environment overrides to apply on top of a clean or inherited base
     * @param inheritEnvironment whether to inherit the parent process environment before applying overrides
     * @param stdoutLog file path capturing standard output
     * @param stderrLog file path capturing standard error
     */
    public record LaunchSpec(
        List<String> command,
        Path workingDirectory,
        Map<String, String> environment,
        boolean inheritEnvironment,
        Path stdoutLog,
        Path stderrLog
    ) {
        /**
         * Validates required launch parameters and creates immutable defensive copies.
         *
         * @param command argv command
         * @param workingDirectory working dir
         * @param environment environment overrides
         * @param inheritEnvironment whether to inherit parent env
         * @param stdoutLog stdout file path
         * @param stderrLog stderr file path
         */
        public LaunchSpec {
            if (command == null || command.isEmpty()) {
                throw new IllegalArgumentException("Launch command must not be empty");
            }
            if (workingDirectory == null) {
                throw new IllegalArgumentException("Working directory must not be null");
            }
            if (stdoutLog == null || stderrLog == null) {
                throw new IllegalArgumentException("Stdout and stderr log paths must not be null");
            }
            command = List.copyOf(command);
            environment = environment == null ? Map.of() : Map.copyOf(environment);
        }
    }

    /**
     * Launches a child process with separate stdout and stderr logs.
     *
     * @param spec immutable launch specification
     * @return managed process handle owning cleanup of its entire descendant tree
     * @throws IOException if directory creation or process start fails
     */
    public static ManagedProcess launch(LaunchSpec spec) throws IOException {
        Files.createDirectories(spec.workingDirectory());
        if (spec.stdoutLog().getParent() != null) {
            Files.createDirectories(spec.stdoutLog().getParent());
        }
        if (spec.stderrLog().getParent() != null) {
            Files.createDirectories(spec.stderrLog().getParent());
        }
        ProcessBuilder pb = new ProcessBuilder(spec.command());
        pb.directory(spec.workingDirectory().toFile());
        if (!spec.inheritEnvironment()) {
            pb.environment().clear();
        }
        pb.environment().putAll(spec.environment());
        pb.redirectOutput(spec.stdoutLog().toFile());
        pb.redirectError(spec.stderrLog().toFile());
        Process process = pb.start();
        return new ManagedProcess(process, spec.stdoutLog(), spec.stderrLog());
    }

    /**
     * Handle for a running child process providing monotonic waits and guaranteed descendant-tree termination.
     */
    public static final class ManagedProcess implements AutoCloseable {
        /** Root of the owned process tree. */
        private final Process process;
        /** Destination for control records emitted on standard output. */
        private final Path stdoutLog;
        /** Separate diagnostic stream for the same child. */
        private final Path stderrLog;

        /**
         * Wraps a newly started child process and its diagnostic log files.
         *
         * @param process started OS process
         * @param stdoutLog stdout capture file
         * @param stderrLog stderr capture file
         */
        private ManagedProcess(Process process, Path stdoutLog, Path stderrLog) {
            this.process = process;
            this.stdoutLog = stdoutLog;
            this.stderrLog = stderrLog;
        }

        /**
         * Returns the operating system PID of the root child process.
         *
         * @return child PID
         */
        public long pid() {
            return process.pid();
        }

        /**
         * Returns the live {@link ProcessHandle} for the root child process.
         *
         * @return root process handle
         */
        public ProcessHandle handle() {
            return process.toHandle();
        }

        /**
         * Waits for process termination within a strict monotonic deadline; kills the entire process tree on expiry.
         *
         * @param deadline maximum monotonic wait duration
         * @return exit code if the process exits before the deadline
         * @throws IllegalStateException if the monotonic deadline expires before exit
         */
        public int awaitExitOrKill(Duration deadline) {
            if (deadline == null || deadline.isNegative()) {
                throw new IllegalArgumentException("Deadline must be non-negative");
            }
            long endNanos = System.nanoTime() + deadline.toNanos();
            while (true) {
                long remaining = endNanos - System.nanoTime();
                if (remaining <= 0) {
                    destroyTree(Duration.ofSeconds(2));
                    throw new IllegalStateException(
                        "Child process PID " + process.pid() + " exceeded monotonic deadline of " + deadline);
                }
                try {
                    if (process.waitFor(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(100)), TimeUnit.NANOSECONDS)) {
                        return process.exitValue();
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    destroyTree(Duration.ofSeconds(2));
                    throw new IllegalStateException("Interrupted while waiting for child process PID " + process.pid(), ex);
                }
            }
        }

        /**
         * Stops the child process and all of its descendants within {@code stopDeadline}, escalating to forced kill.
         *
         * @param stopDeadline maximum graceful termination budget before forced kill
         */
        public void destroyTree(Duration stopDeadline) {
            long graceNanos = stopDeadline == null ? STOP_DEADLINE.toNanos() : Math.max(0L, stopDeadline.toNanos());
            ProcessHandle root = process.toHandle();
            List<ProcessHandle> descendants = snapshotDescendants(root);
            for (ProcessHandle child : descendants) {
                child.destroy();
            }
            root.destroy();

            long endGrace = System.nanoTime() + graceNanos;
            while (System.nanoTime() < endGrace && anyAlive(root, descendants)) {
                sleepQuietly(25);
            }

            List<ProcessHandle> remaining = snapshotDescendants(root);
            List<ProcessHandle> all = new ArrayList<>(remaining);
            all.addAll(descendants);
            for (ProcessHandle child : all) {
                if (child.isAlive()) {
                    child.destroyForcibly();
                }
            }
            if (root.isAlive()) {
                root.destroyForcibly();
            }
            long hardEnd = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < hardEnd && anyAlive(root, all)) {
                sleepQuietly(25);
            }
        }

        /**
         * Reads the captured standard output log as UTF-8 text.
         *
         * @return stdout contents
         * @throws IOException if reading fails
         */
        public String readStdout() throws IOException {
            return Files.exists(stdoutLog) ? Files.readString(stdoutLog, StandardCharsets.UTF_8) : "";
        }

        /**
         * Reads the captured standard error log as UTF-8 text.
         *
         * @return stderr contents
         * @throws IOException if reading fails
         */
        public String readStderr() throws IOException {
            return Files.exists(stderrLog) ? Files.readString(stderrLog, StandardCharsets.UTF_8) : "";
        }

        /**
         * Ensures the process and all descendants are terminated when the handle is closed.
         */
        @Override
        public void close() {
            if (process.isAlive() || !snapshotDescendants(process.toHandle()).isEmpty()) {
                destroyTree(STOP_DEADLINE);
            }
        }

        /**
         * Snapshots all live descendant processes ordered deepest-first so children are signalled cleanly.
         *
         * @param root parent process handle
         * @return list of descendant process handles
         */
        private static List<ProcessHandle> snapshotDescendants(ProcessHandle root) {
            try {
                List<ProcessHandle> list = new ArrayList<>(root.descendants().toList());
                list.sort(Comparator.comparingLong(ProcessHandle::pid).reversed());
                return list;
            } catch (UnsupportedOperationException ex) {
                return List.of();
            }
        }

        /**
         * Checks whether either the root process or any tracked descendant is still alive.
         *
         * @param root root process handle
         * @param descendants tracked descendants
         * @return true if any process remains alive
         */
        private static boolean anyAlive(ProcessHandle root, List<ProcessHandle> descendants) {
            if (root.isAlive()) {
                return true;
            }
            for (ProcessHandle h : descendants) {
                if (h.isAlive()) {
                    return true;
                }
            }
            return false;
        }

        /**
         * Sleeps briefly between process termination polls without swallowing interruption state.
         *
         * @param millis sleep duration in milliseconds
         */
        private static void sleepQuietly(long millis) {
            try {
                Thread.sleep(millis);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
