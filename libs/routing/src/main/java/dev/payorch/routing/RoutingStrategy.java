package dev.payorch.routing;

import java.util.Locale;

public enum RoutingStrategy {
  STATIC,
  SUCCESS_RATE,
  COST_AWARE;

  public String db() {
    return name().toLowerCase(Locale.ROOT);
  }

  public static RoutingStrategy fromConfig(String value) {
    return valueOf(value.toUpperCase(Locale.ROOT).replace('-', '_'));
  }
}
