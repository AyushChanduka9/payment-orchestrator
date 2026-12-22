package dev.payorch.routing;

import static dev.payorch.core.PaymentMethod.CARD;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The Phase 5 exit check in miniature: the degradation scenario's numbers on a fake clock, with the
 * real router and the real breaker. A behaviour test, not a benchmark.
 */
class DegradationTest {
  static final Map<String, Double> HEALTHY = Map.of("alpha", 0.96, "beta", 0.95, "gamma", 0.94);

  @ParameterizedTest
  @ValueSource(longs = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10})
  void trafficLeavesTheDegradedGatewayAndComesBack(long seed) {
    AtomicLong now = new AtomicLong(1_000_000_000L);
    Random world = new Random(seed);
    InMemoryRoutingStats stats = new InMemoryRoutingStats(StatsWindow.defaults(), now::get);
    BreakerGatewayHealth health =
        new BreakerGatewayHealth(
            new CircuitBreaker(
                new InMemoryBreakerStore(),
                BreakerConfig.defaults(),
                now::get,
                new Random(seed + 100)));
    List<GatewayOption> options =
        List.of(
            new GatewayOption("alpha", 1, true, 200, 200),
            new GatewayOption("beta", 2, true, 190, 200),
            new GatewayOption("gamma", 3, true, 210, 200));
    Router router =
        new AdaptiveRouter(
            RoutingConfig.defaults(RoutingStrategy.SUCCESS_RATE),
            (m, c) -> options,
            health,
            stats,
            new Random(seed + 200));

    int[] alpha = new int[600], total = new int[600];
    for (int sec = 0; sec < 600; sec++) {
      boolean degraded = sec >= 200 && sec < 400;
      for (int i = 0; i < 10; i++) {
        String card = world.nextBoolean() ? "411111" : "555555";
        String g =
            router.choose(new RoutingRequest(CARD, "INR", 50_000, card, Set.of())).orElseThrow();
        boolean bad = degraded && g.equals("alpha");
        boolean lost = world.nextDouble() < (bad ? 0.1 : 0.002);
        boolean ok = !lost && world.nextDouble() < (bad ? 0.35 : HEALTHY.get(g));
        boolean declined = !lost && !ok && world.nextDouble() < 0.6;
        if (!declined) stats.record(g, CARD, BankBuckets.of(CARD, card), ok);
        health.record(g, CARD, !ok && !declined);
        total[sec]++;
        if (g.equals("alpha")) alpha[sec]++;
      }
      now.addAndGet(1_000);
    }
    assertThat(share(alpha, total, 60, 200)).as("healthy").isGreaterThan(0.75);
    assertThat(share(alpha, total, 260, 400)).as("degraded").isLessThan(0.10);
    assertThat(share(alpha, total, 520, 600)).as("recovered").isGreaterThan(0.60);
  }

  static double share(int[] part, int[] all, int from, int to) {
    double p = 0, a = 0;
    for (int i = from; i < to; i++) {
      p += part[i];
      a += all[i];
    }
    return p / a;
  }
}
