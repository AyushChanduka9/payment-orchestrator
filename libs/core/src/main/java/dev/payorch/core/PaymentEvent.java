package dev.payorch.core;

/** Things that can happen to a payment. The state machine decides which are legal when. */
public enum PaymentEvent {
  ACCEPTED,
  GATEWAY_CHOSEN,
  NO_GATEWAY_LEFT,
  SUCCESS,
  HARD_DECLINE,
  SOFT_FAILURE,
  UNKNOWN_OUTCOME,
  CONFIRMED_CHARGED,
  CONFIRMED_NOT_CHARGED,
  RESOLUTION_DEADLINE,
  REFUND
}
