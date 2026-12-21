package dev.payorch.routing;

import java.util.List;
import java.util.Optional;

/**
 * Phase 4 router: static priority order. Eligibility is the spec's: supports the method and
 * currency, not already tried for this payment, and currently allowed (breaker closed or probing,
 * not disabled). Phase 5 replaces "first eligible" with scoring over the same eligible set.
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
  public Optional<String> choose(RoutingRequest r) {
    for (GatewayProfile p : profiles) {
      if (p.methods().contains(r.method())
          && p.currencies().contains(r.currency())
          && !r.triedGateways().contains(p.name())
          && availability.allows(p.name(), r.method())) {
        return Optional.of(p.name());
      }
    }
    return Optional.empty();
  }
}
