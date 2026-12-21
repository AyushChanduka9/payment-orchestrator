package dev.payorch.api.payment;

import dev.payorch.core.AttemptOutcome;

/** What we learned about one attempt, and where we learned it. */
public record OutcomeReport(
    AttemptOutcome outcome, String gatewayRef, Long feeMinor, String code, String source) {

  public static OutcomeReport of(AttemptOutcome outcome, String source) {
    return new OutcomeReport(outcome, null, null, null, source);
  }
}
