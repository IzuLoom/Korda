package docs;

import io.github.izuloom.korda.mxc.Mxc;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.concurrent.Executors;

/** Demonstrates full duplex process IO with independent read and write tasks. */
public final class Duplex {
  /** Prevents construction of the executable duplex example. */
  private Duplex() {}

  /** Sends and reads a payload larger than a pipe buffer and validates its round trip. */
  public static void main(String[] args) throws Exception {
    byte[] payload = new byte[512 * 1024];
    for (int i = 0; i < payload.length; i++) payload[i] = (byte) i;
    try (Mxc client = Mxc.create();
         var process = client.spawn(Requests.command("/usr/bin/cat"));
         var tasks = Executors.newVirtualThreadPerTaskExecutor()) {
      var input = process.stdin().orElseThrow();
      var output = process.stdout().orElseThrow();
      var error = process.stderr().orElseThrow();
      var writing = tasks.submit(() -> {
        try (input) { input.write(payload); }
        return null;
      });
      var reading = tasks.submit(() -> {
        var hash = MessageDigest.getInstance("SHA-256");
        byte[] chunk = new byte[8192];
        long count = 0;
        for (int size; (size = output.read(chunk)) != -1;) {
          hash.update(chunk, 0, size);
          count += size;
          if (count > payload.length) throw new AssertionError("Unexpected output size");
        }
        if (count != payload.length) throw new AssertionError("Incomplete output");
        return hash.digest();
      });
      var errors = tasks.submit(() -> error.transferTo(OutputStream.nullOutputStream()));
      var result = process.waitFor();
      writing.get();
      if (result.exitCode() != 0 || errors.get() != 0L
          || !Arrays.equals(reading.get(), MessageDigest.getInstance("SHA-256").digest(payload))) {
        throw new AssertionError("Full-duplex transfer failed");
      }
    }
  }
}
