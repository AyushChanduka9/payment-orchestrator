package dev.payorch.api.payment;

import dev.payorch.core.PaymentState;

public record ApplyResult(Kind kind, PaymentState paymentState, String detail) {
  public enum Kind {
    /** The outcome changed the payment/attempt. */
    APPLIED,
    /** Already known, nothing changed. */
    DUPLICATE,
    /** Contradicts what is recorded; nothing changed. */
    CONFLICT,
    /** No such attempt. */
    UNKNOWN_ATTEMPT
  }
}
