package dev.payorch.routing;

import java.util.Optional;

public interface Router {
  /** Picks the gateway to use next, with the reasons; no gateway if none is eligible. */
  RoutingDecision decide(RoutingRequest request);

  default Optional<String> choose(RoutingRequest request) {
    return decide(request).gateway();
  }
}
