package dev.payorch.api.payment;

public interface OutcomeApplier {
  /**
   * The ONE place an attempt outcome changes payment state, whoever learned it (gateway response or
   * webhook). Safe to call concurrently and repeatedly for the same attempt.
   */
  ApplyResult applyAttemptOutcome(java.util.UUID attemptId, OutcomeReport report);
}
