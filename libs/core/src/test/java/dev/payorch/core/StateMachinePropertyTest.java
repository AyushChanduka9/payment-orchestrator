package dev.payorch.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Optional;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;

/** Random event sequences must never break the machine's rules. */
class StateMachinePropertyTest {

  @Property
  void randomEventSequencesAlwaysEndInALegalStateAndFinalStatesNeverMove(
      @ForAll List<PaymentEvent> events) {
    PaymentState state = PaymentState.CREATED;
    for (PaymentEvent e : events) {
      Optional<PaymentState> next = StateMachine.next(state, e);
      if (state.isFinal()) {
        assertThat(next).isEmpty();
      }
      if (next.isPresent()) {
        state = next.get();
      }
    }
    assertThat(PaymentState.values()).contains(state);
  }

  @Property
  void everyAppliedDecisionMatchesTheStateMachine(
      @ForAll PaymentState payment, @ForAll AttemptState attempt, @ForAll AttemptOutcome outcome) {
    OutcomeDecision d = OutcomeDecider.decide(payment, attempt, outcome);
    if (d instanceof OutcomeDecision.Apply a) {
      assertThat(StateMachine.next(payment, a.event())).contains(a.newPayment());
    }
  }

  @Property
  void applyingTheSameOutcomeTwiceChangesNothingTheSecondTime(
      @ForAll PaymentState payment, @ForAll AttemptState attempt, @ForAll AttemptOutcome outcome) {
    if (OutcomeDecider.decide(payment, attempt, outcome) instanceof OutcomeDecision.Apply a) {
      OutcomeDecision again = OutcomeDecider.decide(a.newPayment(), a.newAttempt(), outcome);
      assertThat(again).isInstanceOf(OutcomeDecision.Duplicate.class);
    }
  }

  @Property
  void aPaymentNeverFailsOverAfterAHardDecline(
      @ForAll PaymentState payment, @ForAll AttemptState attempt) {
    if (OutcomeDecider.decide(payment, attempt, AttemptOutcome.DECLINED)
        instanceof OutcomeDecision.Apply a) {
      assertThat(a.newPayment()).isEqualTo(PaymentState.FAILED);
    }
  }
}
