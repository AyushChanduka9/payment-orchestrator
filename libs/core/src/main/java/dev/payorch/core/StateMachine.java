package dev.payorch.core;

import static dev.payorch.core.PaymentEvent.*;
import static dev.payorch.core.PaymentState.*;

import java.util.Optional;

/**
 * The payment state machine from the spec: a pure table of (state, event) -> next state. No
 * database, no clock. Anything not in the table is illegal and returns empty, so late or duplicate
 * events can never move a payment somewhere it should not go.
 *
 * <p>The safety rule lives here: a payment can reach ROUTING again (fail over) only after a
 * definite soft failure, or after an unknown outcome has been CONFIRMED as not charged. An unknown
 * outcome by itself only ever leads to RESOLVING.
 */
public final class StateMachine {
  private StateMachine() {}

  public static Optional<PaymentState> next(PaymentState state, PaymentEvent event) {
    PaymentState to =
        switch (state) {
          case CREATED -> event == ACCEPTED ? ROUTING : null;
          case ROUTING ->
              switch (event) {
                case GATEWAY_CHOSEN -> ATTEMPT_PENDING;
                case NO_GATEWAY_LEFT -> FAILED;
                default -> null;
              };
          case ATTEMPT_PENDING ->
              switch (event) {
                case SUCCESS -> CAPTURED;
                case HARD_DECLINE -> FAILED;
                case SOFT_FAILURE -> ROUTING;
                case UNKNOWN_OUTCOME -> RESOLVING;
                default -> null;
              };
          case RESOLVING ->
              switch (event) {
                case CONFIRMED_CHARGED -> CAPTURED;
                case CONFIRMED_NOT_CHARGED -> ROUTING;
                // Decision D-025: a hard decline learned while resolving ends the payment.
                case HARD_DECLINE -> FAILED;
                case RESOLUTION_DEADLINE -> NEEDS_REVIEW;
                default -> null;
              };
          case CAPTURED -> event == REFUND ? REFUNDED : null;
          // Parked for a human: never fails over, but proof that the customer WAS charged captures
          // it.
          case NEEDS_REVIEW -> event == CONFIRMED_CHARGED ? CAPTURED : null;
          case FAILED, REFUNDED -> null;
        };
    return Optional.ofNullable(to);
  }
}
