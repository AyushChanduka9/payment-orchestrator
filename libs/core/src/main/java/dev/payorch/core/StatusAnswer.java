package dev.payorch.core;

/** What a gateway's status API told us about an attempt (or failed to tell us). */
public enum StatusAnswer {
  SUCCEEDED,
  DECLINED,
  FAILED,
  /** The gateway has no record of the charge. */
  NOT_FOUND,
  /** The gateway is still processing. */
  PENDING,
  /** The status call itself failed (5xx, timeout, unparseable). Tells us nothing. */
  UNAVAILABLE
}
