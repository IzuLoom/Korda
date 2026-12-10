/** Executes the labeled mechanism fixture and real packaged-client boundary. */
public final class DevSuite {
  private DevSuite() {}

  public static void main(String[] args) throws InterruptedException {
    io.github.izuloom.korda.mxc.dev.DevMechanisms.main(args);
    DevSmoke.main(args);
  }
}
