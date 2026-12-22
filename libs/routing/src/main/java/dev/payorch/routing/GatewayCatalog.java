package dev.payorch.routing;

import dev.payorch.core.PaymentMethod;
import java.util.List;
import java.util.Optional;

/** The gateways that support a method and currency (enabled or not), in priority order. */
@FunctionalInterface
public interface GatewayCatalog {
  List<GatewayOption> options(PaymentMethod method, String currency);

  /** The strategy an operator switched to at runtime, if any. */
  default Optional<RoutingStrategy> strategy() {
    return Optional.empty();
  }
}
