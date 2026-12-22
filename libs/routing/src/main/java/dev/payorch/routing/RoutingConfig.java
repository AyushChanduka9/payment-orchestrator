package dev.payorch.routing;

/**
 * @param tieMargin gateways whose success rate is within this of the best count as tied; priority
 *     then decides, so noise does not move traffic
 * @param priorMean success rate assumed before there is evidence. Optimistic on purpose: when a
 *     gateway's bad results expire it gets another chance
 * @param priorWeight how many results that assumption is worth
 * @param minBankSamples below this a bank bucket is too thin and gateway x method is used
 * @param explorationShare most of the traffic that may be spent on exploration, per instance
 * @param failCostMinor assumed cost of a failed attempt (cost-aware strategy)
 */
public record RoutingConfig(
    RoutingStrategy strategy,
    double tieMargin,
    double priorMean,
    double priorWeight,
    int minBankSamples,
    double explorationShare,
    long failCostMinor) {

  public RoutingConfig {
    if (priorMean <= 0
        || priorMean >= 1
        || priorWeight <= 0
        || tieMargin < 0
        || explorationShare < 0
        || explorationShare > 1
        || failCostMinor < 0) {
      throw new IllegalArgumentException("invalid routing config");
    }
  }

  public static RoutingConfig defaults(RoutingStrategy strategy) {
    return new RoutingConfig(strategy, 0.03, 0.98, 20, 20, 0.05, 500);
  }
}
