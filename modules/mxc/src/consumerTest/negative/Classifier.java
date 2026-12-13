import io.github.izuloom.korda.mxc.RuntimeInfo;

/** Negative compile fixture for classifiers that are absent from the public runtime API. */
final class Classifier {
  /** References the removed classifier accessor to exercise its compile time rejection. */
  String classifier(RuntimeInfo info) {
    return info.classifier();
  }
}
