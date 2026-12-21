package dev.payorch.core;

/** What to do next after a gateway result (the spec's retry and failover policy table). */
public enum FailureAction {
  /** Success: nothing more to do. */
  DONE,
  /** Hard decline: stop, return failed to the merchant, never fail over. */
  STOP,
  /** Definitely not charged and retryable elsewhere: fail over immediately. */
  FAILOVER,
  /** We do not know if it charged: resolve first. */
  RESOLVE,
  /** Our setup for this gateway is wrong: take it out of rotation, then fail over. */
  FAILOVER_AND_DISABLE
}
