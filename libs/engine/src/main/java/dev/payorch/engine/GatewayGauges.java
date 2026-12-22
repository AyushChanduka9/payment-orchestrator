package dev.payorch.engine;

import dev.payorch.core.PaymentMethod;
import dev.payorch.routing.BreakerGatewayHealth;
import dev.payorch.routing.BreakerStore.State;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Series that must exist before anything happens: {@code breaker_state} (0 closed, 1 half-open, 2
 * open) and the double-charge counters at zero.
 */
final class GatewayGauges implements MeterBinder {
  private static final long MAX_AGE_MS = 1_000;

  private final BreakerGatewayHealth health;
  private final List<String> gateways;
  private Map<PaymentMethod, Map<String, State>> states = Map.of();
  private long readAtMs = Long.MIN_VALUE;

  GatewayGauges(BreakerGatewayHealth health, List<String> gateways) {
    this.health = health;
    this.gateways = gateways;
  }

  @Override
  public void bindTo(MeterRegistry registry) {
    for (String g : gateways) {
      registry.counter("double.charges.detected", "gateway", g);
      registry.counter("late.successes.detected", "gateway", g);
      for (PaymentMethod m : PaymentMethod.values()) {
        Gauge.builder("breaker.state", () -> value(g, m))
            .description("0 closed, 1 half-open, 2 open")
            .tag("gateway", g)
            .tag("method", m.db())
            .register(registry);
      }
    }
  }

  /** One scrape asks for every gauge; they share one read per method. */
  private synchronized double value(String gateway, PaymentMethod method) {
    long now = System.nanoTime() / 1_000_000;
    if (readAtMs == Long.MIN_VALUE || now - readAtMs > MAX_AGE_MS) {
      Map<PaymentMethod, Map<String, State>> fresh = new EnumMap<>(PaymentMethod.class);
      for (PaymentMethod m : PaymentMethod.values()) fresh.put(m, health.states(gateways, m));
      states = fresh;
      readAtMs = now;
    }
    return switch (states.get(method).get(gateway)) {
      case CLOSED -> 0;
      case HALF_OPEN -> 1;
      case OPEN -> 2;
    };
  }
}
