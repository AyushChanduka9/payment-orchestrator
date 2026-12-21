package dev.payorch.core;

import static dev.payorch.core.PaymentEvent.*;
import static dev.payorch.core.PaymentState.*;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** The transition table from the spec, cell by cell: every legal move, and nothing else. */
class StateMachineTest {

  record Move(PaymentState from, PaymentEvent event, PaymentState to) {}

  static final List<Move> LEGAL =
      List.of(
          new Move(CREATED, ACCEPTED, ROUTING),
          new Move(ROUTING, GATEWAY_CHOSEN, ATTEMPT_PENDING),
          new Move(ROUTING, NO_GATEWAY_LEFT, FAILED),
          new Move(ATTEMPT_PENDING, SUCCESS, CAPTURED),
          new Move(ATTEMPT_PENDING, HARD_DECLINE, FAILED),
          new Move(ATTEMPT_PENDING, SOFT_FAILURE, ROUTING),
          new Move(ATTEMPT_PENDING, UNKNOWN_OUTCOME, RESOLVING),
          new Move(RESOLVING, CONFIRMED_CHARGED, CAPTURED),
          new Move(RESOLVING, CONFIRMED_NOT_CHARGED, ROUTING),
          // Not in the spec's diagram (decision D-025): a hard decline learned while resolving must
          // stop the payment, never fail over.
          new Move(RESOLVING, HARD_DECLINE, FAILED),
          new Move(RESOLVING, RESOLUTION_DEADLINE, NEEDS_REVIEW),
          // Phase 4 (D-032): proof of a charge for a parked payment captures it. Nothing else
          // moves it: failing over from needs_review stays forbidden.
          new Move(NEEDS_REVIEW, CONFIRMED_CHARGED, CAPTURED),
          new Move(CAPTURED, REFUND, REFUNDED));

  static Stream<Arguments> legal() {
    return LEGAL.stream().map(m -> Arguments.of(m.from(), m.event(), m.to()));
  }

  static Stream<Arguments> illegal() {
    List<Arguments> out = new ArrayList<>();
    for (PaymentState s : PaymentState.values()) {
      for (PaymentEvent e : PaymentEvent.values()) {
        boolean legal = LEGAL.stream().anyMatch(m -> m.from() == s && m.event() == e);
        if (!legal) out.add(Arguments.of(s, e));
      }
    }
    return out.stream();
  }

  @ParameterizedTest(name = "{0} --{1}--> {2}")
  @MethodSource("legal")
  void legalTransition(PaymentState from, PaymentEvent event, PaymentState to) {
    assertThat(StateMachine.next(from, event)).contains(to);
  }

  @ParameterizedTest(name = "{0} cannot handle {1}")
  @MethodSource("illegal")
  void everythingElseIsRejected(PaymentState from, PaymentEvent event) {
    assertThat(StateMachine.next(from, event)).isEqualTo(Optional.empty());
  }

  @ParameterizedTest
  @MethodSource("finalStates")
  void finalStatesHaveNoWayOut(PaymentState state) {
    assertThat(state.isFinal()).isTrue();
    for (PaymentEvent e : PaymentEvent.values()) {
      assertThat(StateMachine.next(state, e)).isEmpty();
    }
  }

  static Stream<PaymentState> finalStates() {
    return Stream.of(FAILED, REFUNDED);
  }

  @org.junit.jupiter.api.Test
  void failoverIsOnlyPossibleFromAConfirmedNotChargedOrDefiniteSoftFailure() {
    // The core safety rule: the only ways back to ROUTING are a definite soft failure from a
    // pending attempt, or a CONFIRMED not-charged result while resolving. An unknown outcome
    // never leads to routing.
    for (PaymentState s : PaymentState.values()) {
      for (PaymentEvent e : PaymentEvent.values()) {
        if (StateMachine.next(s, e).filter(n -> n == ROUTING).isPresent()) {
          assertThat(
                  (s == ATTEMPT_PENDING && e == SOFT_FAILURE)
                      || (s == RESOLVING && e == CONFIRMED_NOT_CHARGED)
                      || (s == CREATED && e == ACCEPTED))
              .as("%s --%s--> ROUTING", s, e)
              .isTrue();
        }
      }
    }
    assertThat(StateMachine.next(ATTEMPT_PENDING, UNKNOWN_OUTCOME)).contains(RESOLVING);
    assertThat(StateMachine.next(RESOLVING, UNKNOWN_OUTCOME)).isEmpty();
  }
}
