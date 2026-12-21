package dev.payorch.core;

/** The verdict of {@link OutcomeDecider}: what to do with a newly learned attempt outcome. */
public sealed interface OutcomeDecision {

  /** Legal: move the attempt to {@code newAttempt} and the payment to {@code newPayment}. */
  record Apply(AttemptState newAttempt, PaymentEvent event, PaymentState newPayment)
      implements OutcomeDecision {}

  /** We already know this (or it is stale information): change nothing. */
  record Duplicate() implements OutcomeDecision {}

  /** Contradicts what is recorded: change nothing, but record it loudly. */
  record Conflict(String reason) implements OutcomeDecision {}

  /**
   * The gateway reports a successful charge for an attempt we had recorded as not charged. The
   * customer's money moved. The payment keeps the state the merchant was told; the charge must be
   * reversed (D-013, D-032).
   */
  record LateSuccess(String reason) implements OutcomeDecision {}
}
