package dev.payorch.core;

import static dev.payorch.core.PaymentState.*;
import static org.assertj.core.api.Assertions.assertThat;

import dev.payorch.core.OutcomeDecision.Apply;
import dev.payorch.core.OutcomeDecision.Conflict;
import dev.payorch.core.OutcomeDecision.Duplicate;
import org.junit.jupiter.api.Test;

/** What happens when we learn an attempt's outcome, from any source, at any time. */
class OutcomeDeciderTest {

  static final AttemptState A_PENDING = AttemptState.PENDING;
  static final AttemptState A_SUCCEEDED = AttemptState.SUCCEEDED;
  static final AttemptState A_DECLINED = AttemptState.DECLINED;
  static final AttemptState A_FAILED = AttemptState.FAILED;
  static final AttemptState A_UNKNOWN = AttemptState.UNKNOWN;
  static final AttemptState A_REVERSED = AttemptState.REVERSED;
  static final AttemptOutcome O_SUCCEEDED = AttemptOutcome.SUCCEEDED;
  static final AttemptOutcome O_DECLINED = AttemptOutcome.DECLINED;
  static final AttemptOutcome O_FAILED = AttemptOutcome.FAILED;
  static final AttemptOutcome O_UNKNOWN = AttemptOutcome.UNKNOWN;

  private static OutcomeDecision decide(PaymentState p, AttemptState a, AttemptOutcome o) {
    return OutcomeDecider.decide(p, a, o);
  }

  // ---- a pending attempt gets its first outcome ---------------------------------------------

  @Test
  void pendingAttemptSucceeds() {
    assertThat(decide(ATTEMPT_PENDING, A_PENDING, O_SUCCEEDED))
        .isEqualTo(new Apply(A_SUCCEEDED, PaymentEvent.SUCCESS, CAPTURED));
  }

  @Test
  void pendingAttemptIsHardDeclined() {
    assertThat(decide(ATTEMPT_PENDING, A_PENDING, O_DECLINED))
        .isEqualTo(new Apply(A_DECLINED, PaymentEvent.HARD_DECLINE, FAILED));
  }

  @Test
  void pendingAttemptFailsDefinitely() {
    assertThat(decide(ATTEMPT_PENDING, A_PENDING, O_FAILED))
        .isEqualTo(new Apply(A_FAILED, PaymentEvent.SOFT_FAILURE, ROUTING));
  }

  @Test
  void pendingAttemptBecomesUnknown() {
    assertThat(decide(ATTEMPT_PENDING, A_PENDING, O_UNKNOWN))
        .isEqualTo(new Apply(A_UNKNOWN, PaymentEvent.UNKNOWN_OUTCOME, RESOLVING));
  }

  // ---- an unknown attempt gets resolved -----------------------------------------------------

  @Test
  void unknownAttemptConfirmedCharged() {
    assertThat(decide(RESOLVING, A_UNKNOWN, O_SUCCEEDED))
        .isEqualTo(new Apply(A_SUCCEEDED, PaymentEvent.CONFIRMED_CHARGED, CAPTURED));
  }

  @Test
  void unknownAttemptConfirmedNotCharged() {
    assertThat(decide(RESOLVING, A_UNKNOWN, O_FAILED))
        .isEqualTo(new Apply(A_FAILED, PaymentEvent.CONFIRMED_NOT_CHARGED, ROUTING));
  }

  @Test
  void unknownAttemptHardDeclinedStopsTheWholePayment() {
    assertThat(decide(RESOLVING, A_UNKNOWN, O_DECLINED))
        .isEqualTo(new Apply(A_DECLINED, PaymentEvent.HARD_DECLINE, FAILED));
  }

  @Test
  void stillUnknownTellsUsNothingNew() {
    assertThat(decide(RESOLVING, A_UNKNOWN, O_UNKNOWN)).isEqualTo(new Duplicate());
  }

  // ---- duplicates and stale information: no change -------------------------------------------

  @Test
  void sameOutcomeTwiceIsADuplicate() {
    assertThat(decide(CAPTURED, A_SUCCEEDED, O_SUCCEEDED)).isEqualTo(new Duplicate());
    assertThat(decide(FAILED, A_DECLINED, O_DECLINED)).isEqualTo(new Duplicate());
    assertThat(decide(ROUTING, A_FAILED, O_FAILED)).isEqualTo(new Duplicate());
    assertThat(decide(FAILED, A_FAILED, O_FAILED)).isEqualTo(new Duplicate());
  }

  @Test
  void anUnknownVerdictArrivingAfterTheAttemptIsSettledIsStale() {
    // e.g. the HTTP call timed out, but the webhook already captured the payment.
    assertThat(decide(CAPTURED, A_SUCCEEDED, O_UNKNOWN)).isEqualTo(new Duplicate());
    assertThat(decide(FAILED, A_DECLINED, O_UNKNOWN)).isEqualTo(new Duplicate());
  }

  // ---- contradictions: never silently overwrite ------------------------------------------------

  @Test
  void successAfterAFailureIsALateSuccessToReverse() {
    // Phase 4 (D-032): the gateway charged after we recorded the attempt as not charged. Money
    // moved, so we must not ignore it; we keep the recorded payment state and reverse the charge.
    assertThat(decide(FAILED, A_DECLINED, O_SUCCEEDED))
        .isInstanceOf(OutcomeDecision.LateSuccess.class);
    assertThat(decide(FAILED, A_FAILED, O_SUCCEEDED))
        .isInstanceOf(OutcomeDecision.LateSuccess.class);
    assertThat(decide(CAPTURED, A_FAILED, O_SUCCEEDED))
        .isInstanceOf(OutcomeDecision.LateSuccess.class);
    assertThat(decide(ROUTING, A_FAILED, O_SUCCEEDED))
        .isInstanceOf(OutcomeDecision.LateSuccess.class);
    assertThat(decide(ATTEMPT_PENDING, A_FAILED, O_SUCCEEDED))
        .isInstanceOf(OutcomeDecision.LateSuccess.class);
  }

  @Test
  void aLateSuccessIsOnlyReportedOnce() {
    // After the first report the attempt is recorded as succeeded, so a repeat is a duplicate.
    assertThat(decide(CAPTURED, A_SUCCEEDED, O_SUCCEEDED)).isEqualTo(new Duplicate());
  }

  @Test
  void aConfirmedSuccessCapturesAPaymentThatWasParkedForReview() {
    assertThat(decide(NEEDS_REVIEW, A_UNKNOWN, O_SUCCEEDED))
        .isEqualTo(new Apply(A_SUCCEEDED, PaymentEvent.CONFIRMED_CHARGED, CAPTURED));
  }

  @Test
  void otherEvidenceDoesNotAutoResolveAParkedPayment() {
    assertThat(decide(NEEDS_REVIEW, A_UNKNOWN, O_FAILED)).isInstanceOf(Conflict.class);
    assertThat(decide(NEEDS_REVIEW, A_UNKNOWN, O_DECLINED)).isInstanceOf(Conflict.class);
  }

  @Test
  void failureAfterASuccessIsAConflict() {
    assertThat(decide(CAPTURED, A_SUCCEEDED, O_DECLINED)).isInstanceOf(Conflict.class);
    assertThat(decide(CAPTURED, A_SUCCEEDED, O_FAILED)).isInstanceOf(Conflict.class);
  }

  @Test
  void declinedAndFailedDisagreeingIsAConflict() {
    assertThat(decide(FAILED, A_DECLINED, O_FAILED)).isInstanceOf(Conflict.class);
    assertThat(decide(ROUTING, A_FAILED, O_DECLINED)).isInstanceOf(Conflict.class);
  }

  @Test
  void anOutcomeForAnAttemptWhosePaymentIsInTheWrongStateIsAConflict() {
    assertThat(decide(CREATED, A_PENDING, O_SUCCEEDED)).isInstanceOf(Conflict.class);
    assertThat(decide(CAPTURED, A_PENDING, O_SUCCEEDED)).isInstanceOf(Conflict.class);
  }

  @Test
  void reversedAttemptsStayReversed() {
    assertThat(decide(CAPTURED, A_REVERSED, O_SUCCEEDED)).isEqualTo(new Duplicate());
    assertThat(decide(CAPTURED, A_REVERSED, O_DECLINED)).isInstanceOf(Conflict.class);
  }
}
