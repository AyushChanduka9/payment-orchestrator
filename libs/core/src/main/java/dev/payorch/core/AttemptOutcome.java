package dev.payorch.core;

/** What we learned about an attempt, from the gateway's response, a webhook or a status check. */
public enum AttemptOutcome {
  SUCCEEDED,
  DECLINED,
  /** Definitely not charged, and not the customer's fault (gateway error, rate limit, config). */
  FAILED,
  /** We do not know whether it was charged. */
  UNKNOWN
}
