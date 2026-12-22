package dev.payorch.routing;

import dev.payorch.routing.RoutingStats.Counts;
import java.util.ArrayList;
import java.util.List;

/**
 * The sliding window, made of fixed time slices: the last {@code windowMs} or the last {@code
 * maxAttempts} results, whichever is smaller. Slices keep the read size constant however busy a
 * bucket is, at the price of the window edge being accurate only to one slice.
 */
public record StatsWindow(long windowMs, long sliceMs, int maxAttempts) {
  public StatsWindow {
    if (sliceMs <= 0 || windowMs < sliceMs || maxAttempts <= 0) {
      throw new IllegalArgumentException("invalid window");
    }
  }

  public static StatsWindow defaults() {
    return new StatsWindow(60_000, 5_000, 500);
  }

  public long sliceOf(long nowMs) {
    return nowMs / sliceMs;
  }

  /** Slice numbers inside the window, newest first. */
  public List<Long> slices(long nowMs) {
    List<Long> out = new ArrayList<>();
    long newest = sliceOf(nowMs);
    for (long i = 0; i < windowMs / sliceMs; i++) out.add(newest - i);
    return out;
  }

  /** Adds slices from the newest back, stopping once {@code maxAttempts} results are covered. */
  public Counts sum(List<Counts> newestFirst) {
    long s = 0, f = 0;
    for (Counts c : newestFirst) {
      if (s + f >= maxAttempts) break;
      s += c.successes();
      f += c.faults();
    }
    return new Counts(s, f);
  }
}
