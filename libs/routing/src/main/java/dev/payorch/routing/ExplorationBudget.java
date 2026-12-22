package dev.payorch.routing;

/**
 * Caps exploration at a share of decisions, per process. Every decision earns {@code share} of a
 * token and exploring costs one, so over any long run at most {@code share} of traffic explores,
 * with a small burst allowed after a quiet spell. Counted locally: a shared count would cost a
 * Redis call per payment for a limit that only needs to be approximate.
 */
final class ExplorationBudget {
  private static final double MAX_TOKENS = 3;
  private final double share;
  private double tokens;

  ExplorationBudget(double share) {
    this.share = share;
  }

  synchronized void earn() {
    tokens = Math.min(MAX_TOKENS, tokens + share);
  }

  synchronized boolean trySpend() {
    // 1e-9: twenty additions of 0.05 must count as one whole token
    if (tokens < 1 - 1e-9) return false;
    tokens -= 1;
    return true;
  }
}
