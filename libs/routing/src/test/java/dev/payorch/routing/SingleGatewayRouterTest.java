package dev.payorch.routing;

import static org.assertj.core.api.Assertions.assertThat;

import dev.payorch.core.PaymentMethod;
import java.util.Set;
import org.junit.jupiter.api.Test;

class SingleGatewayRouterTest {
  private final Router router =
      new SingleGatewayRouter(
          "alpha", Set.of(PaymentMethod.CARD, PaymentMethod.UPI), Set.of("INR"));

  private RoutingRequest request(PaymentMethod m, String currency, Set<String> tried) {
    return new RoutingRequest(m, currency, 1000, tried);
  }

  @Test
  void choosesTheGatewayWhenEligible() {
    assertThat(router.choose(request(PaymentMethod.CARD, "INR", Set.of()))).contains("alpha");
  }

  @Test
  void nothingLeftOnceTheGatewayWasTried() {
    assertThat(router.choose(request(PaymentMethod.CARD, "INR", Set.of("alpha")))).isEmpty();
  }

  @Test
  void rejectsUnsupportedMethodOrCurrency() {
    assertThat(router.choose(request(PaymentMethod.NETBANKING, "INR", Set.of()))).isEmpty();
    assertThat(router.choose(request(PaymentMethod.CARD, "USD", Set.of()))).isEmpty();
  }
}
