package dev.payorch.gateway;

import dev.payorch.core.GatewayResult;
import dev.payorch.core.StatusReport;
import java.time.LocalDate;
import java.util.UUID;

public interface GatewayClient {
  String name();

  /** Never throws for gateway problems: every failure is a {@link GatewayResult}. */
  GatewayResult charge(ChargeCommand command);

  /** Asks the gateway what really happened to an attempt (its id is the gateway's key). */
  StatusReport status(UUID attemptId);

  /**
   * What the gateway says it captured, refunded and voided on this UTC day.
   *
   * @throws IllegalStateException if the report cannot be fetched or read; never a partial report
   */
  SettlementReport settlement(LocalDate date);

  ReversalResult refund(ReversalCommand command);

  /** Cancel a charge before it settles. */
  ReversalResult voidCharge(ReversalCommand command);
}
