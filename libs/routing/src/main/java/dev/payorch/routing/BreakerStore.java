package dev.payorch.routing;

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

  void save(String key, Snapshot snapshot);

  void record(String key, long nowMs, boolean failure);

  /** Events at or after {@code fromMs}. */
  Counts counts(String key, long fromMs, long nowMs);
}
