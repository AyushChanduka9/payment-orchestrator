package dev.payorch.gateway;

import dev.payorch.core.GatewayResult;
import dev.payorch.core.StatusAnswer;
import java.util.UUID;

public interface GatewayClient {
  String name();

  /** Never throws for gateway problems: every failure is a {@link GatewayResult}. */
  GatewayResult charge(ChargeCommand command);

  /** Asks the gateway what really happened to an attempt (its id is the gateway's key). */
  StatusAnswer status(UUID attemptId);

  ReversalResult refund(ReversalCommand command);

  /** Cancel a charge before it settles. */
  ReversalResult voidCharge(ReversalCommand command);
}
