package dev.payorch.routing;

/**
 * @param windowMs rolling window the error rate is computed over
 * @param minSamples do not judge a gateway on fewer calls than this
 * @param failureRate open at or above this fraction of errors plus timeouts
 * @param cooldownMs how long to stay open before probing
 * @param probeShare fraction of traffic let through while half-open
 * @param closeAfterSuccesses consecutive probe successes needed to close again
 */
public record BreakerConfig(
    long windowMs,
    int minSamples,
    double failureRate,
    long cooldownMs,
    double probeShare,
    int closeAfterSuccesses) {
  public static BreakerConfig defaults() {
    return new BreakerConfig(30_000, 20, 0.5, 15_000, 0.1, 3);
  }
}
