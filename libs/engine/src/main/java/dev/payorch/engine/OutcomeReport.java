package dev.payorch.engine;

import dev.payorch.core.AttemptOutcome;

/** What we learned about one attempt, and where we learned it. */
public record OutcomeReport(
    AttemptOutcome outcome,
    String gatewayRef,
    Long feeMinor,
    String code,
    String source,
    Refusal refusal) {

  /** What kind of "not charged" a FAILED report is. */
  public enum Refusal {
    /** The gateway says that the charge failed. */
    REFUSED,
    /** The gateway says that it never heard of the charge. */
    NOT_FOUND,
    /** The gateway did not accept the request at all, so there is nothing it could take back. */
    NOT_ACCEPTED;

    String db() {
      return name().toLowerCase(java.util.Locale.ROOT);
    }
  }

  public OutcomeReport(
      AttemptOutcome outcome, String gatewayRef, Long feeMinor, String code, String source) {
    this(
        outcome,
        gatewayRef,
        feeMinor,
        code,
        source,
        outcome == AttemptOutcome.FAILED ? Refusal.REFUSED : null);
  }

  public static OutcomeReport of(AttemptOutcome outcome, String source) {
    return new OutcomeReport(outcome, null, null, null, source);
  }

  /** The answer to a question we asked just now. A webhook may have been on its way for a while. */
  boolean answersAQuestion() {
    return source.equals("resolver") || source.equals("follow_up");
  }
}
