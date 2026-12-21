package dev.payorch.gateway;

import dev.payorch.core.GatewayResult;

public interface GatewayClient {
  String name();

  /** Never throws for gateway problems: every failure is a {@link GatewayResult}. */
  GatewayResult charge(ChargeCommand command);
}
