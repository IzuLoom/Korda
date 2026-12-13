package io.github.izuloom.korda.mxc;

/**
 * Exact native reason why stored consent is ineffective. Instances are immutable.
 */
public enum ConsentStatusReason {
  /**
   * Exact wire value: no-record.
   */
  NO_RECORD("no-record"),
  /**
   * Exact wire value: store-unreadable.
   */
  STORE_UNREADABLE("store-unreadable"),
  /**
   * Exact wire value: store-malformed.
   */
  STORE_MALFORMED("store-malformed"),
  /**
   * Exact wire value: consent-schema-unsupported.
   */
  CONSENT_SCHEMA_UNSUPPORTED("consent-schema-unsupported"),
  /**
   * Exact wire value: prompt-version-missing.
   */
  PROMPT_VERSION_MISSING("prompt-version-missing"),
  /**
   * Exact wire value: prompt-version-unsupported.
   */
  PROMPT_VERSION_UNSUPPORTED("prompt-version-unsupported"),
  /**
   * Exact wire value: not-applicable.
   */
  NOT_APPLICABLE("not-applicable");
  private final String wireName;

  /**
   * Associates the constant with the protocol spelling.
   *
   * @param wireName the exact spelling used in the native protocol
   */
  private ConsentStatusReason(String wireName) {
    this.wireName = wireName;
  }

  /**
   * Returns this constant's exact, case-sensitive wire spelling. This value is never inferred from
   * enum.name().
   *
   * @return the exact case-sensitive wire identifier
   */
  public String wireName() {
    return wireName;
  }
}
