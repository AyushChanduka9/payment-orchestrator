package dev.payorch.engine;

import dev.payorch.core.PaymentMethod;
import dev.payorch.routing.GatewayCatalog;
import dev.payorch.routing.GatewayOption;
import dev.payorch.routing.RoutingStrategy;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Gateway configuration, cached in memory. A payment never waits for Postgres here (except the very
 * first one): when the copy is older than {@code maxAgeMs} the caller gets it as it is and one
 * background thread reloads it. If a reload fails, the old copy stays in use.
 */
public final class JdbcGatewayCatalog implements GatewayCatalog {
  private static final Logger log = LoggerFactory.getLogger(JdbcGatewayCatalog.class);

  private record Row(PaymentMethod method, Set<String> currencies, GatewayOption option) {}

  private record Loaded(List<Row> rows, Optional<RoutingStrategy> strategy, long atMs) {}

  private final JdbcTemplate jdbc;
  private final long maxAgeMs;
  private final LongSupplier clock;
  private final AtomicBoolean reloading = new AtomicBoolean();
  private volatile Loaded loaded;

  public JdbcGatewayCatalog(JdbcTemplate jdbc, long maxAgeMs, LongSupplier clock) {
    this.jdbc = jdbc;
    this.maxAgeMs = maxAgeMs;
    this.clock = clock;
  }

  @Override
  public List<GatewayOption> options(PaymentMethod method, String currency) {
    Loaded l = loaded;
    if (l == null) {
      l = load();
    } else if (clock.getAsLong() - l.atMs() > maxAgeMs && reloading.compareAndSet(false, true)) {
      Thread.startVirtualThread(this::reload);
    }
    return l.rows().stream()
        .filter(r -> r.method() == method && r.currencies().contains(currency))
        .map(Row::option)
        .toList();
  }

  /** From the same copy as {@link #options}, which also keeps it fresh. */
  @Override
  public Optional<RoutingStrategy> strategy() {
    Loaded l = loaded;
    return (l == null ? load() : l).strategy();
  }

  private void reload() {
    try {
      load();
    } catch (RuntimeException e) {
      log.warn("could not reload gateway configs; keeping the current ones", e);
    } finally {
      reloading.set(false);
    }
  }

  private Loaded load() {
    List<Row> rows =
        jdbc.query(
            "SELECT gateway, method, enabled, priority, currencies, fee_bps, fee_fixed_minor"
                + " FROM gateway_configs ORDER BY method, priority",
            (rs, i) ->
                new Row(
                    PaymentMethod.fromDb(rs.getString("method")),
                    Set.of((String[]) rs.getArray("currencies").getArray()),
                    new GatewayOption(
                        rs.getString("gateway"),
                        rs.getInt("priority"),
                        rs.getBoolean("enabled"),
                        rs.getInt("fee_bps"),
                        rs.getLong("fee_fixed_minor"))));
    Optional<RoutingStrategy> strategy =
        jdbc
            .query(
                "SELECT strategy FROM routing_settings",
                (rs, i) -> RoutingStrategy.fromConfig(rs.getString(1)))
            .stream()
            .findFirst();
    loaded = new Loaded(rows, strategy, clock.getAsLong());
    return loaded;
  }
}
