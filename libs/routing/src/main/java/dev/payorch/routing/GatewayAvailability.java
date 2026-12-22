package dev.payorch.routing;

import dev.payorch.core.PaymentMethod;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Whether a gateway is currently allowed to take traffic for a method (circuit breaker, disabled).
 */
@FunctionalInterface
public interface GatewayAvailability {
  /** PROBE: the breaker is half-open and this payment was picked to test the gateway. */
  enum Admission {
    NORMAL,
    PROBE,
    BLOCKED
  }

  boolean allows(String gateway, PaymentMethod method);

  /** Admission for several gateways at once, so a shared store needs only one read. */
  default Map<String, Admission> admissions(List<String> gateways, PaymentMethod method) {
    Map<String, Admission> out = new LinkedHashMap<>();
    for (String g : gateways) out.put(g, allows(g, method) ? Admission.NORMAL : Admission.BLOCKED);
    return out;
  }

  GatewayAvailability ALWAYS = (g, m) -> true;
}
