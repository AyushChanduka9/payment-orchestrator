package dev.payorch.core;

public sealed interface ResolverDecision {
  /** A conclusive answer: apply this outcome. */
  record Resolved(AttemptOutcome outcome) implements ResolverDecision {}

  /** Not conclusive yet: ask again later. */
  record StillUnknown() implements ResolverDecision {}

  /** Out of time and still not conclusive: a human must look. Never fail over from here. */
  record DeadlineExceeded() implements ResolverDecision {}
}
