/** One entry point executes the identical product codec corpus in JVM and AOT. */
public final class SchemaSuite {
  /** Prevents instantiation of the suite entry point. */
  private SchemaSuite() {}

  /**
   * Runs the public codec tests and both generated comparison suites.
   *
   * @param args arguments passed to each suite
   */
  public static void main(String[] args) {
    SchemaBehavior.main(args);
    io.github.izuloom.korda.mxc.dev.internal.schema.GeneratedCorpus.main(args);
    io.github.izuloom.korda.mxc.internal.json.StableCorpus.main(args);
  }
}
