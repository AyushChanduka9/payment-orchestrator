package dev.payorch.routing;

import static dev.payorch.routing.BreakerStore.State.*;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicLong;
import java.util.random.RandomGenerator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class CircuitBreakerTest {
  static final String KEY = "alpha:card";
  // window 10s, judge from 10 calls, open at 50% errors, 5s cooldown, 20% probes, close after 3
  // successes
  static final BreakerConfig CFG = new BreakerConfig(10_000, 10, 0.5, 5_000, 0.2, 3);

  AtomicLong now;
  CircuitBreaker breaker;

  @BeforeEach
  void setUp() {
    now = new AtomicLong(1_000_000);
    breaker =
        new CircuitBreaker(
            new InMemoryBreakerStore(), CFG, now::get, RandomGenerator.of("L64X128MixRandom"));
  }

  void calls(int successes, int failures) {
    for (int i = 0; i < successes; i++) breaker.record(KEY, false);
    for (int i = 0; i < failures; i++) breaker.record(KEY, true);
  }

  @Test
  void startsClosedAndAllowsTraffic() {
    assertThat(breaker.state(KEY)).isEqualTo(CLOSED);
    assertThat(breaker.allow(KEY)).isTrue();
  }

  @Test
  void doesNotJudgeOnTooFewSamples() {
    calls(0, 9); // 100% errors, but only 9 calls
    assertThat(breaker.state(KEY)).isEqualTo(CLOSED);
  }

  @Test
  void staysClosedBelowTheThreshold() {
    calls(6, 4); // 40%
    assertThat(breaker.state(KEY)).isEqualTo(CLOSED);
    assertThat(breaker.allow(KEY)).isTrue();
  }

  @Test
  void opensWhenTheErrorRateCrossesTheThresholdWithEnoughSamples() {
    calls(5, 5); // exactly 50%
    assertThat(breaker.state(KEY)).isEqualTo(OPEN);
    assertThat(breaker.allow(KEY)).isFalse();
  }

  @Test
  void oldEventsFallOutOfTheWindow() {
    calls(0, 9);
    now.addAndGet(11_000); // those errors are now outside the 10s window
    calls(10, 0);
    assertThat(breaker.state(KEY)).isEqualTo(CLOSED);
  }

  @Test
  void staysOpenDuringTheCooldownThenProbesAShareOfTraffic() {
    calls(0, 10);
    now.addAndGet(4_999);
    assertThat(breaker.allow(KEY)).isFalse();
    now.addAndGet(1);
    int allowed = 0;
    for (int i = 0; i < 1000; i++) if (breaker.allow(KEY)) allowed++;
    assertThat(breaker.state(KEY)).isEqualTo(HALF_OPEN);
    assertThat(allowed).isBetween(120, 280); // about 20% of 1000
  }

  @Test
  void closesAfterEnoughConsecutiveProbeSuccesses() {
    calls(0, 10);
    now.addAndGet(5_000);
    breaker.allow(KEY); // enters half-open
    breaker.record(KEY, false);
    breaker.record(KEY, false);
    assertThat(breaker.state(KEY)).isEqualTo(HALF_OPEN);
    breaker.record(KEY, false);
    assertThat(breaker.state(KEY)).isEqualTo(CLOSED);
    assertThat(breaker.allow(KEY)).isTrue();
  }

  @Test
  void aSingleProbeFailureReopensItAndRestartsTheCooldown() {
    calls(0, 10);
    now.addAndGet(5_000);
    breaker.allow(KEY);
    breaker.record(KEY, false);
    breaker.record(KEY, true);
    assertThat(breaker.state(KEY)).isEqualTo(OPEN);
    now.addAndGet(4_999);
    assertThat(breaker.allow(KEY)).isFalse();
  }

  @Test
  void closingForgetsTheErrorsThatOpenedIt() {
    calls(0, 10);
    now.addAndGet(5_000);
    breaker.allow(KEY);
    for (int i = 0; i < 3; i++) breaker.record(KEY, false);
    assertThat(breaker.state(KEY)).isEqualTo(CLOSED);
    breaker.record(KEY, true); // one error must not instantly reopen on the old failures
    assertThat(breaker.state(KEY)).isEqualTo(CLOSED);
  }

  @Test
  void tripForcesItOpenEvenWithNoTraffic() {
    breaker.trip(KEY);
    assertThat(breaker.state(KEY)).isEqualTo(OPEN);
    assertThat(breaker.allow(KEY)).isFalse();
  }

  @Test
  void breakersForDifferentKeysAreIndependent() {
    calls(0, 10);
    assertThat(breaker.allow("beta:card")).isTrue();
    assertThat(breaker.state("beta:card")).isEqualTo(CLOSED);
  }
}
