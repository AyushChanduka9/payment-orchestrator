package dev.payorch.engine;

import dev.payorch.routing.Router;
import dev.payorch.routing.RoutingDecision;
import dev.payorch.routing.RoutingRequest;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;

/** Measures every decision: {@code routing_latency_seconds} and {@code routing_decisions_total}. */
public final class MeteredRouter implements Router {
  private final Router router;
  private final MeterRegistry registry;
  private final Timer latency;

  public MeteredRouter(Router router, MeterRegistry registry) {
    this.router = router;
    this.registry = registry;
    this.latency =
        Timer.builder("routing.latency")
            .description("Time to choose a gateway, including Redis reads")
            .serviceLevelObjectives(
                Duration.ofMillis(1),
                Duration.ofMillis(2),
                Duration.ofMillis(3),
                Duration.ofMillis(5),
                Duration.ofMillis(10),
                Duration.ofMillis(25),
                Duration.ofMillis(50),
                Duration.ofMillis(100))
            .register(registry);
  }

  @Override
  public RoutingDecision decide(RoutingRequest request) {
    RoutingDecision d = latency.record(() -> router.decide(request));
    registry
        .counter(
            "routing.decisions",
            "gateway",
            d.gateway().orElse("none"),
            "method",
            request.method().db(),
            "strategy",
            d.strategy().db(),
            "exploration",
            String.valueOf(d.exploration()),
            "stats",
            d.statsAvailable() ? "ok" : "unavailable")
        .increment();
    return d;
  }
}
