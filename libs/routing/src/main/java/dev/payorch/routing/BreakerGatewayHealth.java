package dev.payorch.routing;

import dev.payorch.core.PaymentMethod;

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
  public void record(String gateway, PaymentMethod method, boolean failure) {
    breaker.record(key(gateway, method), failure);
  }

  @Override
  public void trip(String gateway, PaymentMethod method) {
    breaker.trip(key(gateway, method));
  }
}
