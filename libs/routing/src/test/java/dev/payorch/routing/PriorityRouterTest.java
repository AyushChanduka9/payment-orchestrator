package dev.payorch.routing;

import static org.assertj.core.api.Assertions.assertThat;

import dev.payorch.core.PaymentMethod;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class PriorityRouterTest {
  static final Set<PaymentMethod> ALL = Set.of(PaymentMethod.values());
  static final List<GatewayProfile> PROFILES =
      List.of(
          new GatewayProfile("alpha", ALL, Set.of("INR")),
          new GatewayProfile("beta", Set.of(PaymentMethod.CARD, PaymentMethod.UPI), Set.of("INR")),
          new GatewayProfile("gamma", ALL, Set.of("INR")));

  static RoutingRequest request(PaymentMethod m, Set<String> tried) {
    return new RoutingRequest(m, "INR", 1000, tried);
  }

  @Test
  void picksTheFirstEligibleInPriorityOrder() {
    Router r = new PriorityRouter(PROFILES, GatewayAvailability.ALWAYS);
    assertThat(r.choose(request(PaymentMethod.CARD, Set.of()))).contains("alpha");
    assertThat(r.choose(request(PaymentMethod.CARD, Set.of("alpha")))).contains("beta");
    assertThat(r.choose(request(PaymentMethod.CARD, Set.of("alpha", "beta")))).contains("gamma");
    assertThat(r.choose(request(PaymentMethod.CARD, Set.of("alpha", "beta", "gamma")))).isEmpty();
  }

  @Test
  void skipsGatewaysThatDoNotSupportTheMethodOrCurrency() {
    Router r = new PriorityRouter(PROFILES, GatewayAvailability.ALWAYS);
    assertThat(r.choose(request(PaymentMethod.NETBANKING, Set.of("alpha")))).contains("gamma");
    assertThat(r.choose(new RoutingRequest(PaymentMethod.CARD, "USD", 1, Set.of()))).isEmpty();
  }

  @Test
  void skipsGatewaysWhoseBreakerIsOpenOrDisabled() {
    Router r = new PriorityRouter(PROFILES, (g, m) -> !g.equals("alpha"));
    assertThat(r.choose(request(PaymentMethod.CARD, Set.of()))).contains("beta");
    Router none = new PriorityRouter(PROFILES, (g, m) -> false);
    assertThat(none.choose(request(PaymentMethod.CARD, Set.of()))).isEmpty();
  }

  @Test
  void availabilityIsPerMethod() {
    Router r =
        new PriorityRouter(PROFILES, (g, m) -> !(g.equals("alpha") && m == PaymentMethod.UPI));
    assertThat(r.choose(request(PaymentMethod.UPI, Set.of()))).contains("beta");
    assertThat(r.choose(request(PaymentMethod.CARD, Set.of()))).contains("alpha");
  }
}
