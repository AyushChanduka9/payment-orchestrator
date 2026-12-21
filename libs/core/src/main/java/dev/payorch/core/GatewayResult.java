package dev.payorch.core;

/**
 * What a gateway call produced. Sealed, so the compiler forces every case to be handled.
 *
 * <p>Rule of thumb: only explicit evidence makes a result {@link Declined} or {@link Failed}
 * ("definitely not charged"). Anything not understood is {@link Unknown}.
 */
public sealed interface GatewayResult {

  record Success(String gatewayRef, long feeMinor) implements GatewayResult {}

  /** Hard decline (insufficient funds, invalid card, risk block): the customer's problem. */
  record Declined(String code) implements GatewayResult {}

  /** Definitely not charged. {@code kind} says whether failing over is the right response. */
  record Failed(Kind kind, String code) implements GatewayResult {
    public enum Kind {
      /** Retryable gateway-side rejection (rate limit...). */
      SOFT,
      /** Our configuration is wrong for this gateway (unsupported method, bad credentials). */
      CONFIG
    }
  }

  /** Timeout, connection reset, 5xx, or anything we cannot interpret. Resolve before acting. */
  record Unknown(String reason) implements GatewayResult {}

  default AttemptOutcome outcome() {
    return switch (this) {
      case Success s -> AttemptOutcome.SUCCEEDED;
      case Declined d -> AttemptOutcome.DECLINED;
      case Failed f -> AttemptOutcome.FAILED;
      case Unknown u -> AttemptOutcome.UNKNOWN;
    };
  }
}
