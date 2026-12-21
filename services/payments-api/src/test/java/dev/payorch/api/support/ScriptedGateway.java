package dev.payorch.api.support;

import dev.payorch.core.GatewayResult;
import dev.payorch.gateway.ChargeCommand;
import dev.payorch.gateway.GatewayClient;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/** A gateway whose behaviour the test scripts, and which records every call it receives. */
public class ScriptedGateway implements GatewayClient {
  /** Thrown to simulate the whole process dying mid-request (nothing catches an Error). */
  public static class ProcessCrash extends Error {}

  public final List<ChargeCommand> calls = new CopyOnWriteArrayList<>();
  public volatile Function<ChargeCommand, GatewayResult> behaviour =
      c -> new GatewayResult.Success("gw_1", 400);

  public void reset() {
    calls.clear();
    behaviour = c -> new GatewayResult.Success("gw_1", 400);
  }

  @Override
  public String name() {
    return "alpha";
  }

  @Override
  public GatewayResult charge(ChargeCommand command) {
    calls.add(command);
    return behaviour.apply(command);
  }
}
