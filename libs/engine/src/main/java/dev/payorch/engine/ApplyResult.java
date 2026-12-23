package dev.payorch.engine;

import dev.payorch.core.PaymentState;

public record ApplyResult(Kind kind, PaymentState paymentState, String detail) {
  public enum Kind {
    /** The outcome changed the payment/attempt. */
    APPLIED,
    /** Already known, nothing changed. */
    DUPLICATE,
    /** "Not charged", but this gateway's word is not good enough yet: we wait and ask again. */
    DOUBTED,
    /** Contradicts what is recorded; nothing changed. */
    CONFLICT,
    /** A charge we had recorded as not charged turned out to be real: a reversal was scheduled. */
    LATE_SUCCESS,
    /** No such attempt. */
    UNKNOWN_ATTEMPT
  }
}
