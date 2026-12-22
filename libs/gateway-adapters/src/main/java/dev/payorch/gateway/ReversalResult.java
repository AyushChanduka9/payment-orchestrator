package dev.payorch.gateway;

public sealed interface ReversalResult {
  /** The gateway confirmed the void or refund. */
  record Done(String gatewayRef) implements ReversalResult {
    public Done() {
      this(null);
    }
  }

  /** A void was refused because the charge already settled: use a refund instead. */
  record WindowClosed() implements ReversalResult {}

  /** The gateway definitely refused (charge not refundable, amount too large...). Needs a human. */
  record Rejected(String code) implements ReversalResult {}

  /** Timeout or 5xx: retry the same reversal id. */
  record Unknown(String reason) implements ReversalResult {}
}
