package dev.payorch.routing;

import java.util.List;
import java.util.Optional;

/**
 * A routing choice with everything needed to explain and re-check it: the numbers every candidate
 * was judged on, including the random sample drawn.
 *
 * @param chosen null if no gateway is eligible
 * @param statsAvailable false if the choice fell back to static priority because stats were down
 */
public record RoutingDecision(
    String chosen,
    RoutingStrategy strategy,
    String reason,
    boolean exploration,
    boolean statsAvailable,
    List<Candidate> candidates) {

  /**
   * @param excluded why the gateway could not be chosen, or null if it was eligible
   * @param level "bank" or "method": which bucket the counts come from; null without stats
   */
  public record Candidate(
      String gateway,
      int priority,
      String excluded,
      String level,
      long successes,
      long faults,
      Double successRate,
      Double sampledRate,
      long feeMinor,
      Double score) {}

  public Optional<String> gateway() {
    return Optional.ofNullable(chosen);
  }

  static RoutingDecision fixed(String chosen, String reason) {
    return new RoutingDecision(chosen, RoutingStrategy.STATIC, reason, false, true, List.of());
  }
}
