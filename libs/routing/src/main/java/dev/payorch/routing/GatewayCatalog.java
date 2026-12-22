package dev.payorch.routing;

import dev.payorch.core.PaymentMethod;
import java.util.List;

/** The gateways that support a method and currency (enabled or not), in priority order. */
@FunctionalInterface
public interface GatewayCatalog {
  List<GatewayOption> options(PaymentMethod method, String currency);
}
