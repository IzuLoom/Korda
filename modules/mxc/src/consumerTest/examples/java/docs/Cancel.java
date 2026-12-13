package docs;

import io.github.izuloom.korda.mxc.Mxc;
import io.github.izuloom.korda.mxc.MxcCleanupException;
import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;

/** Demonstrates asynchronous execution cancellation and the separate cleanup observation. */
public final class Cancel {
  /** Prevents construction of the executable cancellation example. */
  private Cancel() {}

  /** Starts a long running workload, cancels its observation and checks that native cleanup completes. */
  public static void main(String[] args) throws Exception {
    Mxc client = Mxc.create();
    try {
      var operation = client.runAsync(Requests.command("/usr/bin/sleep 10"));
      try {
        var early = operation.await(Duration.ofMillis(10));
        throw new AssertionError("Workload ended before cancellation: " + early.outcome().exitCode());
      } catch (TimeoutException expected) {
        operation.cancel();
      }
      try { operation.await(); }
      catch (CancellationException expected) { /* Result publication only. */ }
      var cleanup = operation.cleanup().toCompletableFuture().get();
      if (!cleanup.nativeResourcesReleased() || !cleanup.failures().isEmpty()) {
        throw new AssertionError("Cleanup did not complete successfully");
      }
    } finally {
      try { client.close(); }
      catch (MxcCleanupException overdue) {
        var eventual = overdue.cleanup().toCompletableFuture().get();
        if (!eventual.nativeResourcesReleased() || !eventual.failures().isEmpty()) throw overdue;
      }
    }
  }
}
