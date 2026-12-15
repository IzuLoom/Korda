package acceptance.performance;

import static acceptance.parity.Observations.require;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** Regressions for the resource sampler and concurrent failure reporting used by both Java launchers. */
final class PerformanceProbeControls {
    /** Prevents construction of the standalone probe controls. */
    private PerformanceProbeControls() {}

    /** Exercises the probe helpers before any backend workload or timing is started. */
    static void run() throws Exception {
        procReadFailures();
        cohortFailures();
        if (System.getProperty("os.name").equals("Linux")) exitedTaskRead();
        System.out.println("Performance probe controls passed");
    }

    /** Distinguishes a vanished task from permission, descriptor and unrelated read failures. */
    private static void procReadFailures() throws Exception {
        String path = "/proc/self/task/123/comm";
        for (var failure : List.of(new NoSuchFileException(path),
                new FileSystemException(path, null, "No such process"), new IOException("No such process"))) {
            require(PerformanceProbe.readProcTask(() -> { throw failure; }) == null, "Exited task was not skipped");
        }
        require(PerformanceProbe.readProcTask(() -> "mxc-io").equals("mxc-io"), "Live task name changed");
        for (var failure : List.of(new AccessDeniedException(path), new IOException("Input/output error"),
                new FileSystemException(path, null, "Too many open files"))) {
            try {
                PerformanceProbe.readProcTask(() -> { throw failure; });
                throw new AssertionError("Unrelated procfs failure was hidden");
            } catch (IOException observed) {
                require(observed == failure, "The original procfs failure was replaced");
            }
        }
    }

    /** Reaps a real Linux task after opening its comm file and before reading the retained descriptor. */
    private static void exitedTaskRead() throws Exception {
        Process child = new ProcessBuilder("/bin/cat").start();
        Path comm = Path.of("/proc", Long.toString(child.pid()), "task", Long.toString(child.pid()), "comm");
        try {
            try (var input = Files.newInputStream(comm)) {
                child.getOutputStream().close();
                require(child.waitFor(5, TimeUnit.SECONDS) && child.exitValue() == 0, "Procfs fixture did not exit");
                require(PerformanceProbe.readProcTask(input::read) == null, "Read of an exited task was not skipped");
                require(PerformanceProbe.readProcTask(() -> Files.readString(comm)) == null,
                        "Open of an exited task was not skipped");
            }
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                require(child.waitFor(5, TimeUnit.SECONDS), "Procfs fixture cleanup timed out");
            }
            child.getOutputStream().close();
            child.getInputStream().close();
            child.getErrorStream().close();
        }
    }

    /** Preserves submission order and exposes the original error regardless of failed participant order. */
    private static void cohortFailures() throws Exception {
        require(PerformanceProbe.collectResults(List.of(CompletableFuture.completedFuture("first"),
                CompletableFuture.completedFuture("second"))).equals(List.of("first", "second")),
                "Successful cohort order changed");
        var origin = new IllegalStateException("Barrier action failed", new IOException("Input/output error"));
        var failed = CompletableFuture.<String>failedFuture(origin);
        var broken = CompletableFuture.<String>failedFuture(new BrokenBarrierException());
        var cancelled = new CompletableFuture<String>();
        cancelled.cancel(false);
        var nestedCancellation = new FutureTask<String>(() -> { throw new CancellationException(); });
        nestedCancellation.run();
        for (var results : List.of(List.of(broken, failed, cancelled), List.of(failed, broken, cancelled),
                List.of(cancelled, broken, failed), List.of(nestedCancellation, broken, failed, cancelled))) {
            try {
                PerformanceProbe.collectResults(results);
                throw new AssertionError("Failed cohort was accepted");
            } catch (ExecutionException observed) {
                require(observed.getCause() == origin, "Broken barrier or cancellation hid the original error");
                require(Arrays.stream(observed.getSuppressed()).anyMatch(
                        failure -> failure.getCause() instanceof BrokenBarrierException), "Lost barrier consequence");
                require(Arrays.stream(observed.getSuppressed()).anyMatch(
                        failure -> failure instanceof CancellationException), "Lost cancelled participant");
            }
        }
    }
}
