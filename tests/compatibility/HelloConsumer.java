package migration;

import io.github.izuloom.korda.mxc.HelloWorld;

/** Compiles and executes only against the immutable 0.1.0 bootstrap release. */
public final class HelloConsumer {
  private HelloConsumer() {}

  public static void main(String[] arguments) {
    if (!"Hello, World!".equals(HelloWorld.greeting())) throw new AssertionError("Old greeting changed");
    HelloWorld.main(new String[0]);
  }
}
