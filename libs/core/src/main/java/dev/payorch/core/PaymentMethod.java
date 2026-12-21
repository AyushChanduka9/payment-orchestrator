package dev.payorch.core;

import java.util.Locale;

public enum PaymentMethod {
  CARD,
  UPI,
  NETBANKING;

  public String db() {
    return name().toLowerCase(Locale.ROOT);
  }

  public static PaymentMethod fromDb(String value) {
    return valueOf(value.toUpperCase(Locale.ROOT));
  }
}
