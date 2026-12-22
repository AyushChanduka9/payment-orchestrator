package dev.payorch.routing;

import dev.payorch.core.PaymentMethod;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Adapts {@link CircuitBreaker} (one per gateway x method) to routing availability and reporting.
 */
public final class BreakerGatewayHealth implements GatewayHealth, GatewayAvailability {
  private final CircuitBreaker breaker;

  public BreakerGatewayHealth(CircuitBreaker breaker) {
    this.breaker = breaker;
  }

  static String key(String gateway, PaymentMethod method) {
    return gateway + ":" + method.db();
  }

  @Override
  public boolean allows(String gateway, PaymentMethod method) {
    return breaker.allow(key(gateway, method));
  }

  @Override
  public Map<String, Admission> admissions(List<String> gateways, PaymentMethod method) {
    Map<String, Admission> byKey =
        breaker.admitAll(gateways.stream().map(g -> key(g, method)).toList());
    Map<String, Admission> out = new LinkedHashMap<>();
    for (String g : gateways) out.put(g, byKey.get(key(g, method)));
    return out;
  }

  /** Breaker state per gateway for one method, for display. Redis down reads as closed. */
  public Map<String, BreakerStore.State> states(List<String> gateways, PaymentMethod method) {
    Map<String, BreakerStore.State> byKey =
        breaker.states(gateways.stream().map(g -> key(g, method)).toList());
    Map<String, BreakerStore.State> out = new LinkedHashMap<>();
    for (String g : gateways) out.put(g, byKey.get(key(g, method)));
    return out;
  }

  @Override
  public void record(String gateway, PaymentMethod method, boolean failure) {
    breaker.record(key(gateway, method), failure);
  }

  @Override
  public void trip(String gateway, PaymentMethod method) {
    breaker.trip(key(gateway, method));
  }
}
