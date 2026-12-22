package dev.payorch.engine.testing;

import dev.payorch.core.GatewayResult;
import dev.payorch.core.StatusAnswer;
import dev.payorch.core.StatusReport;
import dev.payorch.gateway.ChargeCommand;
import dev.payorch.gateway.GatewayClient;
import dev.payorch.gateway.ReversalCommand;
import dev.payorch.gateway.ReversalResult;
import dev.payorch.gateway.SettlementReport;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/** A gateway whose behaviour the test scripts, and which records every call it receives. */
public class ScriptedGateway implements GatewayClient {
  /** Thrown to simulate the whole process dying mid-request (nothing catches an Error). */
  public static class ProcessCrash extends Error {}

  private final String name;

  public ScriptedGateway(String name) {
    this.name = name;
  }

  public final List<ChargeCommand> calls = new CopyOnWriteArrayList<>();
  public final List<UUID> statusCalls = new CopyOnWriteArrayList<>();
  public final List<String> reversalCalls = new CopyOnWriteArrayList<>();
  public volatile Function<ChargeCommand, GatewayResult> behaviour =
      c -> new GatewayResult.Success("gw_1", 400);
  public volatile Function<UUID, StatusReport> statusBehaviour =
      id -> StatusReport.of(StatusAnswer.UNAVAILABLE);
  public volatile Function<String, ReversalResult> reversalBehaviour =
      kind -> new ReversalResult.Done();

  public volatile Function<LocalDate, String> settlementBehaviour =
      d -> SettlementReport.HEADER + "\n";

  public void reset() {
    settlementBehaviour = d -> SettlementReport.HEADER + "\n";
    calls.clear();
    statusCalls.clear();
    reversalCalls.clear();
    behaviour = c -> new GatewayResult.Success("gw_1", 400);
    statusBehaviour = id -> StatusReport.of(StatusAnswer.UNAVAILABLE);
    reversalBehaviour = kind -> new ReversalResult.Done();
  }

  @Override
  public String name() {
    return name;
  }

  @Override
  public GatewayResult charge(ChargeCommand command) {
    calls.add(command);
    return behaviour.apply(command);
  }

  @Override
  public StatusReport status(UUID attemptId) {
    statusCalls.add(attemptId);
    return statusBehaviour.apply(attemptId);
  }

  @Override
  public SettlementReport settlement(LocalDate date) {
    return SettlementReport.parse(settlementBehaviour.apply(date));
  }

  @Override
  public ReversalResult refund(ReversalCommand command) {
    reversalCalls.add("refund:" + command.reversalId());
    return reversalBehaviour.apply("refund");
  }

  @Override
  public ReversalResult voidCharge(ReversalCommand command) {
    reversalCalls.add("void:" + command.reversalId());
    return reversalBehaviour.apply("void");
  }
}
