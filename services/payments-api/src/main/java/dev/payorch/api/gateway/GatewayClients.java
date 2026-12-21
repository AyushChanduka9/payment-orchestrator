package dev.payorch.api.gateway;

import dev.payorch.gateway.GatewayClient;
import java.util.Map;

/** Lookup of the configured gateway adapters by name. A bean so tests can swap in a fake. */
public record GatewayClients(Map<String, GatewayClient> byName) {
  public GatewayClient get(String name) {
    GatewayClient c = byName.get(name);
    if (c == null) throw new IllegalArgumentException("no client for gateway " + name);
    return c;
  }
}
