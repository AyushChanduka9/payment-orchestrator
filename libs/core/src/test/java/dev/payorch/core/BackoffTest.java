package dev.payorch.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.random.RandomGenerator;
import org.junit.jupiter.api.Test;

class BackoffTest {
  final RandomGenerator random = RandomGenerator.of("L64X128MixRandom");

  @Test
  void neverExceedsTheExponentialCeilingOrTheCap() {
    for (int attempt = 0; attempt < 70; attempt++) { // 70 would overflow a naive 2^n
      long ceiling = Math.min(30_000, 500L * (1L << Math.min(attempt, 40)));
      for (int i = 0; i < 200; i++) {
        long d = Backoff.delayMs(attempt, 500, 30_000, random);
        assertThat(d).isBetween(0L, ceiling);
      }
    }
  }

  @Test
  void jitterSpreadsDelaysOutInsteadOfBunchingThem() {
    long min = Long.MAX_VALUE, max = 0;
    for (int i = 0; i < 500; i++) {
      long d = Backoff.delayMs(4, 500, 30_000, random);
      min = Math.min(min, d);
      max = Math.max(max, d);
    }
    assertThat(max - min).isGreaterThan(4_000); // ceiling is 8000
  }

  @Test
  void firstAttemptCeilingIsTheBase() {
    for (int i = 0; i < 200; i++)
      assertThat(Backoff.delayMs(0, 500, 30_000, random)).isBetween(0L, 500L);
  }
}
