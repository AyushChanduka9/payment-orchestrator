package dev.payorch.routing;

import dev.payorch.routing.BreakerStore.Snapshot;
import dev.payorch.routing.BreakerStore.State;
import java.util.function.LongSupplier;
import java.util.random.RandomGenerator;

/**
 * One breaker per (gateway, method) key; state lives in a {@link BreakerStore} so every API
 * instance sees the same state.
 *
 * <pre>
 *   CLOSED --error rate over window crosses threshold (and enough samples)--> OPEN
 *   OPEN   --cooldown elapsed--> HALF_OPEN (a share of traffic probes)
 *   HALF_OPEN --N consecutive probe successes--> CLOSED     (any probe failure --> OPEN)
 * </pre>
 *
 * Errors that opened it are forgotten when it closes (the window starts at the state change).
 */
public final class CircuitBreaker {
  private final BreakerStore store;
  private final BreakerConfig config;
  private final LongSupplier clock;
  private final RandomGenerator random;

  public CircuitBreaker(
      BreakerStore store, BreakerConfig config, LongSupplier clock, RandomGenerator random) {
    this.store = store;
    this.config = config;
    this.clock = clock;
    this.random = random;
  }

  private Snapshot snapshot(String key) {
    Snapshot s = store.load(key);
    return s == null ? Snapshot.closed(0) : s;
  }

  public boolean allow(String key) {
    Snapshot s = snapshot(key);
    long now = clock.getAsLong();
    switch (s.state()) {
      case CLOSED:
        return true;
      case OPEN:
        if (now - s.sinceMs() < config.cooldownMs()) return false;
        store.save(key, new Snapshot(State.HALF_OPEN, now, 0));
        return probe();
      default:
        return probe();
    }
  }

  private boolean probe() {
    return random.nextDouble() < config.probeShare();
  }

  public void record(String key, boolean failure) {
    long now = clock.getAsLong();
    store.record(key, now, failure);
    Snapshot s = snapshot(key);
    switch (s.state()) {
      case CLOSED -> {
        long from = Math.max(s.sinceMs(), now - config.windowMs());
        BreakerStore.Counts c = store.counts(key, from, now);
        if (c.total() >= config.minSamples()
            && (double) c.failures() / c.total() >= config.failureRate()) {
          store.save(key, new Snapshot(State.OPEN, now, 0));
        }
      }
      case HALF_OPEN -> {
        if (failure) {
          store.save(key, new Snapshot(State.OPEN, now, 0));
        } else if (s.probeSuccesses() + 1 >= config.closeAfterSuccesses()) {
          store.save(key, Snapshot.closed(now));
        } else {
          store.save(key, new Snapshot(State.HALF_OPEN, s.sinceMs(), s.probeSuccesses() + 1));
        }
      }
      case OPEN -> {} // a late result from a call made before it opened: already accounted for
    }
  }

  /** Force the breaker open (config errors): it still re-probes after the cooldown. */
  public void trip(String key) {
    store.save(key, new Snapshot(State.OPEN, clock.getAsLong(), 0));
  }

  public State state(String key) {
    return snapshot(key).state();
  }
}
