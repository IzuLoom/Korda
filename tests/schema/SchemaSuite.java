/** One entry point executes the identical product codec corpus in JVM and AOT. */
public final class SchemaSuite {
  private SchemaSuite() {}

  public static void main(String[] args) {
    SchemaBehavior.main(args);
    io.github.izuloom.korda.mxc.dev.internal.schema.GeneratedCorpus.main(args);
    io.github.izuloom.korda.mxc.internal.json.StableCorpus.main(args);
  }
}
