package dev.payorch.gateway;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.payorch.core.GatewayResult;
import dev.payorch.core.GatewayResult.Failed;
import dev.payorch.core.Money;
import dev.payorch.core.PaymentMethod;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

/** The adapter over real HTTP, with a fake gateway that misbehaves on demand. */
class SimulatedGatewayClientTest {

  @RegisterExtension
  static WireMockExtension wm =
      WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

  private final GatewayClient client =
      new SimulatedGatewayClient(
          "alpha",
          wm.baseUrl() + "/gateways/alpha",
          Duration.ofMillis(500),
          Duration.ofMillis(400));

  private ChargeCommand command(UUID id) {
    return new ChargeCommand(id, Money.of(10_000, "INR"), PaymentMethod.CARD, "411111", "ord-1");
  }

  @Test
  void sendsTheAttemptIdAsTheIdempotencyKeyAndTheDocumentedBody() {
    UUID id = UUID.randomUUID();
    wm.stubFor(
        post("/gateways/alpha/charges")
            .willReturn(
                okJson("{}")
                    .withStatus(201)
                    .withBody(
                        "{\"status\":\"succeeded\",\"gateway_ref\":\"g_1\",\"fee_minor\":400}")));
    assertThat(client.charge(command(id))).isEqualTo(new GatewayResult.Success("g_1", 400));
    wm.verify(
        postRequestedFor(urlEqualTo("/gateways/alpha/charges"))
            .withHeader("Idempotency-Key", equalTo(id.toString()))
            .withRequestBody(
                equalToJson(
                    "{\"amount_minor\":10000,\"currency\":\"INR\",\"method\":\"card\",\"instrument\":\"411111\",\"reference\":\"ord-1\"}")));
  }

  @Test
  void mapsDeclineAndRateLimitAndConfigErrors() {
    wm.stubFor(
        post("/gateways/alpha/charges")
            .willReturn(aResponse().withStatus(402).withBody("{\"code\":\"risk_block\"}")));
    assertThat(client.charge(command(UUID.randomUUID())))
        .isEqualTo(new GatewayResult.Declined("risk_block"));
    wm.stubFor(
        post("/gateways/alpha/charges").willReturn(aResponse().withStatus(429).withBody("{}")));
    assertThat(client.charge(command(UUID.randomUUID())))
        .isEqualTo(new Failed(Failed.Kind.SOFT, "rate_limited"));
    wm.stubFor(
        post("/gateways/alpha/charges")
            .willReturn(
                aResponse()
                    .withStatus(400)
                    .withBody("{\"error\":{\"code\":\"unsupported_method\"}}")));
    assertThat(client.charge(command(UUID.randomUUID())))
        .isEqualTo(new Failed(Failed.Kind.CONFIG, "unsupported_method"));
  }

  @Test
  void aServerErrorIsUnknownBecauseItMayHaveCharged() {
    wm.stubFor(
        post("/gateways/alpha/charges")
            .willReturn(aResponse().withStatus(503).withBody("{\"status\":\"failed\"}")));
    assertThat(client.charge(command(UUID.randomUUID()))).isInstanceOf(GatewayResult.Unknown.class);
  }

  @Test
  void aSlowGatewayTimesOutAsUnknown() {
    wm.stubFor(
        post("/gateways/alpha/charges")
            .willReturn(
                aResponse()
                    .withStatus(201)
                    .withFixedDelay(2000)
                    .withBody("{\"status\":\"succeeded\",\"gateway_ref\":\"g\",\"fee_minor\":0}")));
    long start = System.nanoTime();
    assertThat(client.charge(command(UUID.randomUUID()))).isInstanceOf(GatewayResult.Unknown.class);
    assertThat(Duration.ofNanos(System.nanoTime() - start))
        .isLessThan(Duration.ofMillis(1500)); // read timeout bites
  }

  @Test
  void connectionResetEmptyResponseAndGarbageAreUnknown() {
    for (Fault fault :
        new Fault[] {
          Fault.CONNECTION_RESET_BY_PEER,
          Fault.EMPTY_RESPONSE,
          Fault.MALFORMED_RESPONSE_CHUNK,
          Fault.RANDOM_DATA_THEN_CLOSE
        }) {
      wm.stubFor(post("/gateways/alpha/charges").willReturn(aResponse().withFault(fault)));
      assertThat(client.charge(command(UUID.randomUUID())))
          .as(fault.name())
          .isInstanceOf(GatewayResult.Unknown.class);
    }
  }

  @Test
  void nothingListeningIsUnknownToo() {
    GatewayClient dead =
        new SimulatedGatewayClient(
            "alpha",
            "http://127.0.0.1:1/gateways/alpha",
            Duration.ofMillis(300),
            Duration.ofMillis(300));
    assertThat(dead.charge(command(UUID.randomUUID()))).isInstanceOf(GatewayResult.Unknown.class);
  }
}
