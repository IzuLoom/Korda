package io.github.izuloom.korda.mxc;

/**
 * Exact native reason why stored consent is ineffective. Validation: Non-null and immutable-value
 * rules apply. Values own defensive immutable copies; byte-array inputs and outputs are cloned.
 * Collections preserve order, reject null members and are unmodifiable. No native resource is
 * retained. Immutable values may be freely shared across threads.
 */
public enum ConsentStatusReason {
  /**
   * Exact wire value: no-record. Values own defensive immutable copies; byte-array inputs and
   * outputs are cloned. Collections preserve order, reject null members and are unmodifiable. No
   * native resource is retained. Immutable values may be freely shared across threads.
   */
  NO_RECORD("no-record"),
  /**
   * Exact wire value: store-unreadable. Values own defensive immutable copies; byte-array inputs
   * and outputs are cloned. Collections preserve order, reject null members and are unmodifiable.
   * No native resource is retained. Immutable values may be freely shared across threads.
   */
  STORE_UNREADABLE("store-unreadable"),
  /**
   * Exact wire value: store-malformed. Values own defensive immutable copies; byte-array inputs and
   * outputs are cloned. Collections preserve order, reject null members and are unmodifiable. No
   * native resource is retained. Immutable values may be freely shared across threads.
   */
  STORE_MALFORMED("store-malformed"),
  /**
   * Exact wire value: consent-schema-unsupported. Values own defensive immutable copies; byte-array
   * inputs and outputs are cloned. Collections preserve order, reject null members and are
   * unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   */
  CONSENT_SCHEMA_UNSUPPORTED("consent-schema-unsupported"),
  /**
   * Exact wire value: prompt-version-missing. Values own defensive immutable copies; byte-array
   * inputs and outputs are cloned. Collections preserve order, reject null members and are
   * unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   */
  PROMPT_VERSION_MISSING("prompt-version-missing"),
  /**
   * Exact wire value: prompt-version-unsupported. Values own defensive immutable copies; byte-array
   * inputs and outputs are cloned. Collections preserve order, reject null members and are
   * unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   */
  PROMPT_VERSION_UNSUPPORTED("prompt-version-unsupported"),
  /**
   * Exact wire value: not-applicable. Values own defensive immutable copies; byte-array inputs and
   * outputs are cloned. Collections preserve order, reject null members and are unmodifiable. No
   * native resource is retained. Immutable values may be freely shared across threads.
   */
  NOT_APPLICABLE("not-applicable");
  private final String wireName;

  private ConsentStatusReason(String wireName) {
    this.wireName = wireName;
  }

  /**
   * Returns this constant's exact, case-sensitive wire spelling. This value is never inferred from
   * enum.name(). Values own defensive immutable copies; byte-array inputs and outputs are cloned.
   * Collections preserve order, reject null members and are unmodifiable. No native resource is
   * retained. Immutable values may be freely shared across threads.
   *
   * @return the value described above
   */
  public String wireName() {
    return wireName;
  }
}
