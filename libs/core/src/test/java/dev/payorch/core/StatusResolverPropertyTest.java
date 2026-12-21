package dev.payorch.core;

import static org.assertj.core.api.Assertions.assertThat;

import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.LongRange;

class StatusResolverPropertyTest {
  /** The core safety rule: a payment may only be told "not charged" on explicit evidence. */
  @Property
  void failoverIsOnlyEverPermittedOnExplicitEvidence(
      @ForAll StatusAnswer answer,
      @ForAll @LongRange(min = 0, max = 200_000) long age,
      @ForAll @LongRange(min = 0, max = 60_000) long minNotFound,
      @ForAll boolean pastDeadline) {
    ResolverDecision d = StatusResolver.decide(answer, age, minNotFound, pastDeadline);
    if (d instanceof ResolverDecision.Resolved r && r.outcome() == AttemptOutcome.FAILED) {
      boolean explicit =
          answer == StatusAnswer.FAILED || (answer == StatusAnswer.NOT_FOUND && age >= minNotFound);
      assertThat(explicit).isTrue();
    }
    if (answer == StatusAnswer.PENDING || answer == StatusAnswer.UNAVAILABLE) {
      assertThat(d).isNotInstanceOf(ResolverDecision.Resolved.class);
    }
  }
}
