package dev.payorch.engine;

import java.util.List;
import java.util.Map;

/**
 * Stops a service from starting with a key that is published in this repository. The development
 * defaults make {@code make up} work without any setup; the price is that forgetting to set a real
 * key would go unnoticed, so outside a developer's machine it is an error.
 */
public final class RealSecrets {
  private static final int SHORTEST = 24;

  public RealSecrets(boolean required, Map<String, String> secrets) {
    if (!required) return;
    List<String> bad =
        secrets.entrySet().stream()
            .filter(e -> e.getValue().length() < SHORTEST)
            .map(Map.Entry::getKey)
            .sorted()
            .toList();
    // The names only: this message ends up in a log.
    if (!bad.isEmpty()) {
      throw new IllegalStateException(
          "real secrets are required, but these are development defaults or too short: "
              + String.join(", ", bad));
    }
  }
}
