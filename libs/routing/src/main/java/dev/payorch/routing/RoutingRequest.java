package dev.payorch.routing;

import dev.payorch.core.PaymentMethod;
import java.util.Set;

/** What the router needs to know about a payment, and which gateways it has already tried. */
public record RoutingRequest(
    PaymentMethod method,
    String currency,
    long amountMinor,
    String instrument,
    Set<String> triedGateways) {

  public RoutingRequest(
      PaymentMethod method, String currency, long amountMinor, Set<String> triedGateways) {
    this(method, currency, amountMinor, "", triedGateways);
  }
}
