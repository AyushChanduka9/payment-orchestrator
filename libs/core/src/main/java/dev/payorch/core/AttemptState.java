package dev.payorch.core;

import java.util.Locale;

/** State of one gateway attempt, underneath the payment. */
public enum AttemptState {
  PENDING,
  SUCCEEDED,
  DECLINED,
  FAILED,
  UNKNOWN,
  REVERSED;

  public String db() {
    return name().toLowerCase(Locale.ROOT);
  }

  public static AttemptState fromDb(String value) {
    return valueOf(value.toUpperCase(Locale.ROOT));
  }
}
