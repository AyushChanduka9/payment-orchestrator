package dev.payorch.api.admin;

import dev.payorch.api.web.ApiException;
import dev.payorch.core.PaymentMethod;
import dev.payorch.routing.BankBuckets;
import dev.payorch.routing.BreakerGatewayHealth;
import dev.payorch.routing.BreakerStore;
import dev.payorch.routing.RoutingStats;
import dev.payorch.routing.RoutingStats.Counts;
import dev.payorch.routing.RoutingStats.GatewayCounts;
import dev.payorch.routing.RoutingStrategy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * What routing knows right now, and the switches an operator has. Changes are stored in Postgres;
 * every instance picks them up when its cached copy expires (5 s), and they survive a restart.
 */
public class RoutingAdmin {
  private static final Logger log = LoggerFactory.getLogger(RoutingAdmin.class);

  /** Null fields are left as they are; a null method means every method. */
  public record GatewayChange(
      PaymentMethod method, Boolean enabled, Integer feeBps, Long feeFixedMinor) {}

  private final JdbcTemplate jdbc;
  private final TransactionTemplate tx;
  private final RoutingStats stats;
  private final BreakerGatewayHealth health;
  private final RoutingStrategy configured;

  public RoutingAdmin(
      JdbcTemplate jdbc,
      TransactionTemplate tx,
      RoutingStats stats,
      BreakerGatewayHealth health,
      RoutingStrategy configured) {
    this.jdbc = jdbc;
    this.tx = tx;
    this.stats = stats;
    this.health = health;
    this.configured = configured;
  }

  public Map<String, Object> stats() {
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("strategy", strategy());
    List<Map<String, Object>> rows =
        jdbc.queryForList(
            "SELECT gateway, method, enabled, priority, fee_bps, fee_fixed_minor"
                + " FROM gateway_configs ORDER BY method, priority");
    boolean available = true;
    for (PaymentMethod m : PaymentMethod.values()) {
      List<Map<String, Object>> ofMethod =
          rows.stream().filter(r -> m.db().equals(r.get("method"))).toList();
      List<String> gateways = ofMethod.stream().map(r -> (String) r.get("gateway")).toList();
      Map<String, BreakerStore.State> breakers = health.states(gateways, m);
      Map<String, Map<String, GatewayCounts>> byBank = new LinkedHashMap<>();
      try {
        for (String bank : BankBuckets.all(m)) byBank.put(bank, stats.read(gateways, m, bank));
      } catch (RoutingStats.Unavailable e) {
        available = false; // Redis is down: routing itself uses static priority now
        byBank.clear();
      }
      for (Map<String, Object> row : ofMethod) {
        String g = (String) row.get("gateway");
        row.put("breaker", breakers.get(g).name().toLowerCase(Locale.ROOT));
        Counts all =
            byBank.values().stream()
                .findFirst()
                .map(x -> x.getOrDefault(g, GatewayCounts.NONE).method())
                .orElse(Counts.NONE);
        putCounts(row, all);
        List<Map<String, Object>> banks = new ArrayList<>();
        byBank.forEach((bank, counts) -> {
          Counts c = counts.getOrDefault(g, GatewayCounts.NONE).bank();
          if (c.total() == 0) return;
          Map<String, Object> b = new LinkedHashMap<>();
          b.put("bank", bank);
          putCounts(b, c);
          banks.add(b);
        });
        row.put("banks", banks);
      }
    }
    out.put("stats_available", available);
    out.put("gateways", rows);
    return out;
  }

  /** The success rate is null without data: "unknown" is not "0%". */
  private static void putCounts(Map<String, Object> row, Counts c) {
    row.put("successes", c.successes());
    row.put("faults", c.faults());
    row.put("success_rate", c.total() == 0 ? null : (double) c.successes() / c.total());
  }

  private String strategy() {
    return jdbc.queryForList("SELECT strategy FROM routing_settings", String.class).stream()
        .findFirst()
        .orElse(configured.db());
  }

  public void switchStrategy(RoutingStrategy to) {
    jdbc.update(
        "INSERT INTO routing_settings (strategy) VALUES (?)"
            + " ON CONFLICT (only_row) DO UPDATE SET strategy = excluded.strategy, updated_at = now()",
        to.db());
    log.warn("operator switched the routing strategy to {}", to.db());
  }

  public void change(String gateway, GatewayChange c) {
    tx.executeWithoutResult(st -> {
      // Lock all rows, always in the same order: two operators switching off different gateways
      // must see each other, or together they could switch off the last one.
      List<Map<String, Object>> rows =
          jdbc.queryForList(
              "SELECT gateway, method, enabled FROM gateway_configs"
                  + " ORDER BY method, gateway FOR UPDATE");
      if (rows.stream().noneMatch(r -> gateway.equals(r.get("gateway")))) {
        throw new ApiException(404, "unknown_gateway", "no such gateway");
      }
      String method = c.method() == null ? null : c.method().db();
      jdbc.update(
          "UPDATE gateway_configs SET enabled = COALESCE(?, enabled), fee_bps = COALESCE(?, fee_bps),"
              + " fee_fixed_minor = COALESCE(?, fee_fixed_minor), updated_at = now()"
              + " WHERE gateway = ? AND method = COALESCE(?, method)",
          c.enabled(),
          c.feeBps(),
          c.feeFixedMinor(),
          gateway,
          method);
      List<String> dead =
          jdbc.queryForList(
              "SELECT method FROM gateway_configs GROUP BY method HAVING NOT bool_or(enabled)",
              String.class);
      if (Boolean.FALSE.equals(c.enabled()) && !dead.isEmpty()) {
        throw new ApiException(
            409,
            "last_enabled_gateway",
            "this would leave no gateway for some methods",
            Map.of("methods", dead));
      }
    });
    log.warn("operator changed gateway {}: {}", gateway, c);
  }
}
