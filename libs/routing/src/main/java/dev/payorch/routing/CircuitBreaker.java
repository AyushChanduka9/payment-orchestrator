package dev.payorch.routing;

import dev.payorch.routing.BreakerStore.Snapshot;
import dev.payorch.routing.BreakerStore.State;
import dev.payorch.routing.GatewayAvailability.Admission;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
    return admit(key, snapshot(key)) != Admission.BLOCKED;
  }

  /**
   * {@link #allow} for several keys with one read, saying which admissions are half-open probes.
   */
  public Map<String, Admission> admitAll(List<String> keys) {
    Map<String, Snapshot> snapshots = store.loadAll(keys);
    Map<String, Admission> out = new LinkedHashMap<>();
    for (String k : keys) out.put(k, admit(k, snapshots.getOrDefault(k, Snapshot.closed(0))));
    return out;
  }

  private Admission admit(String key, Snapshot s) {
    if (s.state() == State.CLOSED) return Admission.NORMAL;
    if (s.state() == State.OPEN) {
      long now = clock.getAsLong();
      if (now - s.sinceMs() < config.cooldownMs()) return Admission.BLOCKED;
      store.save(key, new Snapshot(State.HALF_OPEN, now, 0));
    }
    return probe() ? Admission.PROBE : Admission.BLOCKED;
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

  /** The stored state of several keys, for display; unlike {@link #admitAll} it changes nothing. */
  public Map<String, State> states(List<String> keys) {
    Map<String, Snapshot> snapshots = store.loadAll(keys);
    Map<String, State> out = new LinkedHashMap<>();
    for (String k : keys) out.put(k, snapshots.getOrDefault(k, Snapshot.closed(0)).state());
    return out;
  }

  public State state(String key) {
    return snapshot(key).state();
  }
}
