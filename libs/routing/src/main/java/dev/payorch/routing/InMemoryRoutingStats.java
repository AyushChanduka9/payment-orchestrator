package dev.payorch.routing;

import dev.payorch.core.PaymentMethod;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

/** Single-process stats for tests and simulations. The services use Redis. */
public final class InMemoryRoutingStats implements RoutingStats {
  private record Key(String gateway, PaymentMethod method, String bank, long slice) {}

  private static final String ALL_BANKS = "*";
  private final Map<Key, Counts> counts = new HashMap<>();
  private final StatsWindow window;
  private final LongSupplier clock;

  public InMemoryRoutingStats(StatsWindow window, LongSupplier clock) {
    this.window = window;
    this.clock = clock;
  }

  @Override
  public synchronized void record(String g, PaymentMethod m, String bank, boolean success) {
    long slice = window.sliceOf(clock.getAsLong());
    Counts one = success ? new Counts(1, 0) : new Counts(0, 1);
    for (String b : List.of(bank, ALL_BANKS)) {
      counts.merge(
          new Key(g, m, b, slice),
          one,
          (x, y) -> new Counts(x.successes() + y.successes(), x.faults() + y.faults()));
    }
  }

  @Override
  public synchronized Map<String, GatewayCounts> read(
      List<String> gateways, PaymentMethod m, String bank) {
    Map<String, GatewayCounts> out = new LinkedHashMap<>();
    for (String g : gateways) {
      out.put(g, new GatewayCounts(sum(g, m, bank), sum(g, m, ALL_BANKS)));
    }
    return out;
  }

  private Counts sum(String g, PaymentMethod m, String bank) {
    return window.sum(
        window.slices(clock.getAsLong()).stream()
            .map(s -> counts.getOrDefault(new Key(g, m, bank, s), Counts.NONE))
            .toList());
  }
}
