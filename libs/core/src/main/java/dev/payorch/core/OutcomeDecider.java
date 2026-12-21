package dev.payorch.core;

import dev.payorch.core.OutcomeDecision.Apply;
import dev.payorch.core.OutcomeDecision.Conflict;
import dev.payorch.core.OutcomeDecision.Duplicate;

/**
 * Decides what to do when we learn the outcome of an attempt, from ANY source (the gateway's HTTP
 * response, a webhook, later a status check). Pure: it looks at the payment's state, the attempt's
 * state and the new outcome, and answers Apply, Duplicate or Conflict.
 *
 * <p>Because every source goes through this one function, the race between "the gateway answered"
 * and "the webhook arrived" has one set of rules, whichever wins.
 */
public final class OutcomeDecider {
  private OutcomeDecider() {}

  public static OutcomeDecision decide(
      PaymentState payment, AttemptState attempt, AttemptOutcome outcome) {
    return switch (attempt) {
      case PENDING -> fromPending(payment, outcome);
      case UNKNOWN -> fromUnknown(payment, outcome);
      case SUCCEEDED -> settled(attempt, outcome, AttemptOutcome.SUCCEEDED);
      case DECLINED -> settled(attempt, outcome, AttemptOutcome.DECLINED);
      case FAILED -> settled(attempt, outcome, AttemptOutcome.FAILED);
      case REVERSED ->
          outcome == AttemptOutcome.SUCCEEDED || outcome == AttemptOutcome.UNKNOWN
              ? new Duplicate() // the success is already known, and already reversed
              : new Conflict("attempt already reversed, got " + outcome);
    };
  }

  private static OutcomeDecision fromPending(PaymentState payment, AttemptOutcome outcome) {
    if (payment != PaymentState.ATTEMPT_PENDING) {
      return new Conflict("attempt is pending but payment is " + payment);
    }
    return switch (outcome) {
      case SUCCEEDED ->
          new Apply(AttemptState.SUCCEEDED, PaymentEvent.SUCCESS, PaymentState.CAPTURED);
      case DECLINED ->
          new Apply(AttemptState.DECLINED, PaymentEvent.HARD_DECLINE, PaymentState.FAILED);
      case FAILED ->
          new Apply(AttemptState.FAILED, PaymentEvent.SOFT_FAILURE, PaymentState.ROUTING);
      case UNKNOWN ->
          new Apply(AttemptState.UNKNOWN, PaymentEvent.UNKNOWN_OUTCOME, PaymentState.RESOLVING);
    };
  }

  private static OutcomeDecision fromUnknown(PaymentState payment, AttemptOutcome outcome) {
    if (outcome == AttemptOutcome.UNKNOWN) {
      return new Duplicate(); // "still don't know" adds nothing
    }
    if (payment != PaymentState.RESOLVING) {
      // e.g. needs_review: the resolution deadline already passed. Phase 4 decides what to do.
      return new Conflict("attempt is unknown but payment is " + payment);
    }
    return switch (outcome) {
      case SUCCEEDED ->
          new Apply(AttemptState.SUCCEEDED, PaymentEvent.CONFIRMED_CHARGED, PaymentState.CAPTURED);
      case DECLINED ->
          new Apply(AttemptState.DECLINED, PaymentEvent.HARD_DECLINE, PaymentState.FAILED);
      case FAILED ->
          new Apply(AttemptState.FAILED, PaymentEvent.CONFIRMED_NOT_CHARGED, PaymentState.ROUTING);
      case UNKNOWN -> new Duplicate();
    };
  }

  /**
   * The attempt already has a final answer: repeat = Duplicate, stale unknown = Duplicate, else
   * Conflict.
   */
  private static OutcomeDecision settled(
      AttemptState recorded, AttemptOutcome incoming, AttemptOutcome recordedAs) {
    if (incoming == recordedAs || incoming == AttemptOutcome.UNKNOWN) {
      return new Duplicate();
    }
    return new Conflict("attempt already " + recorded + ", got " + incoming);
  }
}
