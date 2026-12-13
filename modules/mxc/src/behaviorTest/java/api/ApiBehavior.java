import io.github.izuloom.korda.mxc.BackendId;
import io.github.izuloom.korda.mxc.CaptureDenialsResult;
import io.github.izuloom.korda.mxc.CaptureOptions;
import io.github.izuloom.korda.mxc.CleanupReport;
import io.github.izuloom.korda.mxc.ClientOptions;
import io.github.izuloom.korda.mxc.ConsentActionResult;
import io.github.izuloom.korda.mxc.ConsentState;
import io.github.izuloom.korda.mxc.ErrorCode;
import io.github.izuloom.korda.mxc.ExecutionResult;
import io.github.izuloom.korda.mxc.MxcCleanupException;
import io.github.izuloom.korda.mxc.MxcException;
import io.github.izuloom.korda.mxc.NativeErrorDetail;
import io.github.izuloom.korda.mxc.PtySize;
import io.github.izuloom.korda.mxc.TelemetryPolicy;
import io.github.izuloom.korda.mxc.TerminationReason;
import io.github.izuloom.korda.mxc.WaitResult;
import java.math.BigInteger;
import java.nio.charset.CharacterCodingException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/** Detached values and argument validation need no native or backend fixture. */
public final class ApiBehavior {
  private static int count;

  /** Prevents construction of the standalone public API behavior suite. */
  private ApiBehavior() {}

  /** Counts one assertion and reports its ordinal if the public contract fails. */
  private static void check(boolean condition) {
    count++;
    if (!condition) throw new AssertionError("API assertion " + count);
  }

  /** Requires the supplied invalid call to throw an IllegalArgumentException. */
  private static void invalid(Runnable runnable) {
    count++;
    try {
      runnable.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Expected invalid argument " + count);
  }

  /** Verifies public option defaults, argument validation and immutable configuration values. */
  public static void main(String[] args) throws Exception {
    check(ClientOptions.defaults().maxActiveProcesses() == 64);
    check(ClientOptions.defaults().streamBufferBytes() == 262144);
    check(ClientOptions.defaults().closeTimeout().equals(Duration.ofSeconds(5)));
    check(ClientOptions.defaults().drainTimeout().equals(Duration.ofSeconds(2)));
    invalid(() -> ClientOptions.builder().maxActiveProcesses(0).build());
    invalid(() -> ClientOptions.builder().maxActiveProcesses(4097).build());
    invalid(() -> ClientOptions.builder().streamBufferBytes(4095).build());
    invalid(() -> ClientOptions.builder().closeTimeout(Duration.ZERO).build());
    invalid(() -> ClientOptions.builder().runtimeDirectory(Path.of("relative")).build());
    check(PtySize.defaults().equals(new PtySize(80, 24)));
    invalid(() -> new PtySize(32768, 24));
    invalid(() -> new PtySize(80, 0));
    check(new WaitResult(0, false, TerminationReason.EXITED).succeeded());
    check(!new WaitResult(7, false, TerminationReason.EXITED).succeeded());
    check(!new WaitResult(0, true, TerminationReason.EXITED).succeeded());
    byte[] input = {1, 2, 3};
    var capture = CaptureOptions.defaults().withInput(input);
    input[0] = 9;
    check(capture.input()[0] == 1);
    byte[] exposed = capture.input();
    exposed[0] = 8;
    check(capture.input()[0] == 1);
    check(capture.equals(CaptureOptions.defaults().withInput(new byte[] {1, 2, 3})));
    check(
        capture.hashCode() == CaptureOptions.defaults().withInput(new byte[] {1, 2, 3}).hashCode());
    var result =
        new ExecutionResult(
            new WaitResult(7, false, TerminationReason.EXITED),
            new byte[] {(byte) 0xff, 0},
            new byte[] {1},
            List.of("sensitive warning"),
            Optional.empty(),
            false,
            true);
    check(result.stdout()[0] == (byte) 0xff);
    result.stdout()[0] = 0;
    check(result.stdout()[0] == (byte) 0xff);
    check(!result.toString().contains("sensitive"));
    try {
      result.stdoutUtf8();
      throw new AssertionError("Malformed UTF-8 accepted");
    } catch (CharacterCodingException expected) {
      count++;
    }
    var detail =
        new NativeErrorDetail(
            12,
            Optional.of("secret command"),
            Optional.empty(),
            Optional.empty(),
            Optional.empty());
    check(!detail.toString().contains("secret"));
    var exception =
        new MxcException(
            ErrorCode.BACKEND_ERROR,
            "Backend failed",
            Optional.of(detail),
            Optional.of(result),
            Optional.empty());
    check(!exception.toString().contains("secret"));
    check(exception.nativeDetail().orElseThrow().message().orElseThrow().equals("secret command"));
    var cleanup = new CompletableFuture<CleanupReport>();
    var overdue = new MxcCleanupException("Cleanup pending", cleanup, Optional.empty());
    check(overdue.code() == ErrorCode.CLEANUP_TIMEOUT);
    overdue.cleanup().toCompletableFuture().complete(new CleanupReport(true, List.of()));
    check(!cleanup.isDone());
    cleanup.complete(new CleanupReport(true, List.of()));
    check(overdue.cleanup().toCompletableFuture().get().succeeded());
    check(!ConsentState.NOT_APPLICABLE.allowsCollection());
    check(TelemetryPolicy.NOT_APPLICABLE.allowsCollection());
    check(!ConsentState.NOT_APPLICABLE.needsPrompt());
    check(ConsentActionResult.NOT_APPLICABLE.wireName().equals("notApplicable"));
    check(ConsentState.NOT_APPLICABLE.wireName().equals("not-applicable"));
    var unknown = new BackendId("unknown-future-backend");
    check(unknown.wireName().equals("unknown-future-backend"));
    invalid(() ->
        new CaptureDenialsResult(
            Path.of("x"), 0, BigInteger.ONE.shiftLeft(64), false, Optional.empty()));
    System.out.println("API_BEHAVIOR assertions=" + count);
  }
}
