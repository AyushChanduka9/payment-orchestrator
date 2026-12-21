package dev.payorch.core;

import java.util.random.RandomGenerator;

public final class Backoff {
  private Backoff() {}

  /**
   * Exponential backoff with full jitter: uniform in [0, min(cap, base * 2^attempt)]. Full jitter
   * (rather than "base * 2^n plus a little") stops many waiting payments from retrying in lockstep.
   */
  public static long delayMs(int attempt, long baseMs, long capMs, RandomGenerator random) {
    int shift = Math.min(Math.max(attempt, 0), 30);
    long ceiling = baseMs > (capMs >> shift) ? capMs : baseMs << shift; // no overflow
    return random.nextLong(ceiling + 1);
  }
}
