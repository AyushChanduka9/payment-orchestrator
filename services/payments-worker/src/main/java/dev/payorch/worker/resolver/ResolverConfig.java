package dev.payorch.worker.resolver;

import java.time.Duration;

/**
 * @param minNotFoundAge a 404 from the status API is believed only once the attempt is this old
 * @param backoffBase first retry ceiling; doubles each check up to {@code backoffCap}
 * @param claimLease how long a claimed check is reserved before another worker may retry it
 * @param needsReviewRecheck how often a parked payment is re-checked for proof of a charge
 * @param driveBudget request budget handed to the payment driver after a resolution
 */
public record ResolverConfig(
    Duration minNotFoundAge,
    Duration backoffBase,
    Duration backoffCap,
    Duration claimLease,
    Duration needsReviewRecheck,
    int batchSize,
    Duration driveBudget) {
  public static ResolverConfig defaults() {
    return new ResolverConfig(
        Duration.ofSeconds(5),
        Duration.ofMillis(500),
        Duration.ofSeconds(10),
        Duration.ofSeconds(30),
        Duration.ofMinutes(5),
        20,
        Duration.ofSeconds(10));
  }
}
