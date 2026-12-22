package dev.payorch.routing;

import java.util.List;

/**
 * The simplest router: static priority order, no stats. Used where a test needs fixed routing.
 * Eligibility is the spec's: supports the method and currency, not already tried for this payment,
 * and currently allowed (breaker closed or probing, not disabled). The services use {@link
 * AdaptiveRouter}.
 */
public final class PriorityRouter implements Router {
  private final List<GatewayProfile> profiles;
  private final GatewayAvailability availability;

  public PriorityRouter(
      List<GatewayProfile> profilesInPriorityOrder, GatewayAvailability availability) {
    this.profiles = List.copyOf(profilesInPriorityOrder);
    this.availability = availability;
  }

  @Override
  public RoutingDecision decide(RoutingRequest r) {
    for (GatewayProfile p : profiles) {
      if (p.methods().contains(r.method())
          && p.currencies().contains(r.currency())
          && !r.triedGateways().contains(p.name())
          && availability.allows(p.name(), r.method())) {
        return RoutingDecision.fixed(p.name(), "first eligible in priority order");
      }
    }
    return RoutingDecision.fixed(null, "no eligible gateway");
  }
}
