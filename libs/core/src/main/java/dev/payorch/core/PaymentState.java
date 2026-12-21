package dev.payorch.core;

import java.util.Locale;

/** The eight payment states from the spec. The database stores the lowercase name. */
public enum PaymentState {
  CREATED,
  ROUTING,
  ATTEMPT_PENDING,
  RESOLVING,
  CAPTURED,
  FAILED,
  NEEDS_REVIEW,
  REFUNDED;

  public String db() {
    return name().toLowerCase(Locale.ROOT);
  }

  public static PaymentState fromDb(String value) {
    return valueOf(value.toUpperCase(Locale.ROOT));
  }

  /**
   * No transition leaves these states (needs_review is resolved by a human, outside the machine).
   */
  public boolean isFinal() {
    return this == FAILED || this == REFUNDED || this == NEEDS_REVIEW;
  }
}
