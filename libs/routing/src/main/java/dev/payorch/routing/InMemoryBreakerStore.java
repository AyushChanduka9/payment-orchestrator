package dev.payorch.routing;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class InMemoryBreakerStore implements BreakerStore {
  private record Event(long at, boolean failure) {}

  private final Map<String, Snapshot> snapshots = new HashMap<>();
  private final Map<String, List<Event>> events = new HashMap<>();

  @Override
  public synchronized Snapshot load(String key) {
    return snapshots.get(key);
  }

  @Override
  public synchronized void save(String key, Snapshot snapshot) {
    snapshots.put(key, snapshot);
  }

  @Override
  public synchronized void record(String key, long nowMs, boolean failure) {
    events.computeIfAbsent(key, k -> new ArrayList<>()).add(new Event(nowMs, failure));
  }

  @Override
  public synchronized Counts counts(String key, long fromMs, long nowMs) {
    int total = 0, failures = 0;
    for (Event e : events.getOrDefault(key, List.of())) {
      if (e.at() >= fromMs && e.at() <= nowMs) {
        total++;
        if (e.failure()) failures++;
      }
    }
    return new Counts(total, failures);
  }
}
