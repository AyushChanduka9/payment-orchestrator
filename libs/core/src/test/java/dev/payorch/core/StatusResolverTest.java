package dev.payorch.core;

import static org.assertj.core.api.Assertions.assertThat;

import dev.payorch.core.ResolverDecision.DeadlineExceeded;
import dev.payorch.core.ResolverDecision.Resolved;
import dev.payorch.core.ResolverDecision.StillUnknown;
import org.junit.jupiter.api.Test;

class StatusResolverTest {
  static final long MIN_404 = 5_000;

  static ResolverDecision decide(StatusAnswer a, long age, boolean pastDeadline) {
    return StatusResolver.decide(a, age, MIN_404, pastDeadline);
  }

  @Test
  void conclusiveAnswersResolve() {
    assertThat(decide(StatusAnswer.SUCCEEDED, 0, false))
        .isEqualTo(new Resolved(AttemptOutcome.SUCCEEDED));
    assertThat(decide(StatusAnswer.DECLINED, 0, false))
        .isEqualTo(new Resolved(AttemptOutcome.DECLINED));
    assertThat(decide(StatusAnswer.FAILED, 0, false))
        .isEqualTo(new Resolved(AttemptOutcome.FAILED));
  }

  @Test
  void aConclusiveAnswerStillWinsAfterTheDeadline() {
    // More information is always better than giving up, as long as the payment is still resolving.
    assertThat(decide(StatusAnswer.SUCCEEDED, 90_000, true))
        .isEqualTo(new Resolved(AttemptOutcome.SUCCEEDED));
    assertThat(decide(StatusAnswer.NOT_FOUND, 90_000, true))
        .isEqualTo(new Resolved(AttemptOutcome.FAILED));
  }

  @Test
  void notFoundIsOnlyBelievedOnceTheAttemptIsOldEnough() {
    assertThat(decide(StatusAnswer.NOT_FOUND, MIN_404 - 1, false)).isEqualTo(new StillUnknown());
    assertThat(decide(StatusAnswer.NOT_FOUND, MIN_404, false))
        .isEqualTo(new Resolved(AttemptOutcome.FAILED));
  }

  @Test
  void pendingAndUnavailableTellUsNothing() {
    for (StatusAnswer a : new StatusAnswer[] {StatusAnswer.PENDING, StatusAnswer.UNAVAILABLE}) {
      assertThat(decide(a, 10_000, false)).as(a.name()).isEqualTo(new StillUnknown());
      assertThat(decide(a, 90_000, true)).as(a.name()).isEqualTo(new DeadlineExceeded());
    }
  }

  @Test
  void aTooEarlyNotFoundAfterTheDeadlineIsStillNotConclusive() {
    assertThat(decide(StatusAnswer.NOT_FOUND, 100, true)).isEqualTo(new DeadlineExceeded());
  }
}
