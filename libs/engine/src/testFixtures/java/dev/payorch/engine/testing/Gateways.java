package dev.payorch.engine.testing;

import dev.payorch.engine.GatewayClients;
import java.util.Map;

/** The three scripted gateways a test run uses, and the GatewayClients built from them. */
public class Gateways {
  public final ScriptedGateway alpha = new ScriptedGateway("alpha");
  public final ScriptedGateway beta = new ScriptedGateway("beta");
  public final ScriptedGateway gamma = new ScriptedGateway("gamma");

  public void reset() {
    alpha.reset();
    beta.reset();
    gamma.reset();
  }

  public GatewayClients clients() {
    return new GatewayClients(Map.of("alpha", alpha, "beta", beta, "gamma", gamma));
  }
}
