package dev.payorch.routing;

import dev.payorch.core.PaymentMethod;
import java.util.Optional;
import java.util.Set;

/**
 * Phase 3 router: one gateway. It already applies the spec's eligibility rules (supports the method
 * and currency, not already tried); scoring and several gateways arrive in Phase 5.
 */
public final class SingleGatewayRouter implements Router {
  private final String gateway;
  private final Set<PaymentMethod> methods;
  private final Set<String> currencies;

  public SingleGatewayRouter(String gateway, Set<PaymentMethod> methods, Set<String> currencies) {
    this.gateway = gateway;
    this.methods = Set.copyOf(methods);
    this.currencies = Set.copyOf(currencies);
  }

  @Override
  public Optional<String> choose(RoutingRequest request) {
    boolean eligible =
        methods.contains(request.method())
            && currencies.contains(request.currency())
            && !request.triedGateways().contains(gateway);
    return eligible ? Optional.of(gateway) : Optional.empty();
  }
}
