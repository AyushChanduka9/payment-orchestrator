package dev.payorch.worker.reversal;

import java.time.Duration;

/**
 * @param maxTries after this many failed tries a reversal needs a human
 */
public record ReversalConfig(
    Duration claimLease, Duration retryBase, Duration retryCap, int maxTries, int batchSize) {
  public static ReversalConfig defaults() {
    return new ReversalConfig(
        Duration.ofSeconds(60), Duration.ofSeconds(2), Duration.ofMinutes(5), 8, 20);
  }
}
