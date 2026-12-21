package dev.payorch.routing;

import java.util.Optional;

public interface Router {
  /** The gateway to use next, or empty if no eligible gateway is left. */
  Optional<String> choose(RoutingRequest request);
}
