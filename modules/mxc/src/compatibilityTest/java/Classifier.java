import io.github.izuloom.korda.mxc.RuntimeInfo;

/** A compile rejection fixture for the retired research accessor. */
final class Classifier {
  /**
   * Refers to the accessor whose removal is checked by the migration suite.
   *
   * @param info the current runtime information type
   * @return the retired classifier value
   */
  String classifier(RuntimeInfo info) {
    return info.classifier();
  }
}
