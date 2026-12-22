package dev.payorch.routing;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Where circuit-breaker state lives. In memory for tests, Redis in the services so every API
 * instance sees the same state. Writes are last-writer-wins: a breaker is a load-shedding hint, not
 * a money-safety mechanism, so a lost update only shifts a transition by a few requests.
 */
public interface BreakerStore {
  enum State {
    CLOSED,
    OPEN,
    HALF_OPEN
  }

  /** {@code sinceMs}: when the state was entered; events before it are ignored by the window. */
  record Snapshot(State state, long sinceMs, int probeSuccesses) {
    public static Snapshot closed(long now) {
      return new Snapshot(State.CLOSED, now, 0);
    }
  }

  record Counts(int total, int failures) {}

  Snapshot load(String key);

  /** Snapshots for several keys; missing ones are absent. Redis answers this in one round trip. */
  default Map<String, Snapshot> loadAll(List<String> keys) {
    Map<String, Snapshot> out = new HashMap<>();
    for (String k : keys) {
      Snapshot s = load(k);
      if (s != null) out.put(k, s);
    }
    return out;
  }

  void save(String key, Snapshot snapshot);

  void record(String key, long nowMs, boolean failure);

  /** Events at or after {@code fromMs}. */
  Counts counts(String key, long fromMs, long nowMs);
}
