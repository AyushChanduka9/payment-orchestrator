package dev.payorch.routing;

import dev.payorch.core.PaymentMethod;

/**
 * Whether a gateway is currently allowed to take traffic for a method (circuit breaker, disabled).
 */
@FunctionalInterface
public interface GatewayAvailability {
  boolean allows(String gateway, PaymentMethod method);

  GatewayAvailability ALWAYS = (g, m) -> true;
}
