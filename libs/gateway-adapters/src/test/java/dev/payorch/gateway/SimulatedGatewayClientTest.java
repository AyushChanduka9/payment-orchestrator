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

  /**
   * The first HTTP call in a fresh JVM (class loading, HttpClient start-up) can take longer than
   * these tests' deliberately short read timeout. Pay that one-off cost here, not in a random test.
   */
  @org.junit.jupiter.api.BeforeAll
  static void warmUp() {
    wm.stubFor(get("/warmup").willReturn(ok()));
    GatewayClient warm =
        new SimulatedGatewayClient(
            "warm", wm.baseUrl(), Duration.ofSeconds(5), Duration.ofSeconds(5));
    warm.status(UUID.randomUUID());
    warm.charge(
        new ChargeCommand(UUID.randomUUID(), Money.of(1, "INR"), PaymentMethod.CARD, "4", "w"));
  }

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

  /**
   * Some HTTP libraries repeat a request on their own when they get one of these answers. Whether a
   * charge is tried again is the engine's decision, never the library's.
   */
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(ints = {429, 500, 502, 503, 504})
  void aChargeIsSentExactlyOnce_evenIfTheGatewaySaysTryAgain(int status) {
    wm.stubFor(
        post("/gateways/alpha/charges")
            .willReturn(aResponse().withStatus(status).withHeader("Retry-After", "0")));
    client.charge(command(UUID.randomUUID()));
    wm.verify(1, postRequestedFor(urlEqualTo("/gateways/alpha/charges")));
  }

  @Test
  void aChargeWhoseConnectionBreaksIsNotRepeatedEither() {
    wm.stubFor(
        post("/gateways/alpha/charges")
            .willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));
    client.charge(command(UUID.randomUUID()));
    wm.verify(1, postRequestedFor(urlEqualTo("/gateways/alpha/charges")));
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

  // ---- status / refund / void over HTTP
  // -----------------------------------------------------------

  @Test
  void statusAsksForTheAttemptIdAndMapsTheAnswer() {
    UUID id = UUID.randomUUID();
    wm.stubFor(
        get("/gateways/alpha/charges/" + id).willReturn(okJson("{\"status\":\"succeeded\"}")));
    assertThat(client.status(id).answer()).isEqualTo(dev.payorch.core.StatusAnswer.SUCCEEDED);
    UUID other = UUID.randomUUID();
    wm.stubFor(
        get("/gateways/alpha/charges/" + other)
            .willReturn(
                aResponse().withStatus(404).withBody("{\"id\":\"x\",\"status\":\"not_found\"}")));
    assertThat(client.status(other).answer()).isEqualTo(dev.payorch.core.StatusAnswer.NOT_FOUND);
  }

  @Test
  void aStatusCallThatTimesOutOrBreaksTellsUsNothing() {
    UUID id = UUID.randomUUID();
    wm.stubFor(
        get("/gateways/alpha/charges/" + id)
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withFixedDelay(2000)
                    .withBody("{\"status\":\"failed\"}")));
    assertThat(client.status(id).answer()).isEqualTo(dev.payorch.core.StatusAnswer.UNAVAILABLE);
    UUID id2 = UUID.randomUUID();
    wm.stubFor(
        get("/gateways/alpha/charges/" + id2)
            .willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));
    assertThat(client.status(id2).answer()).isEqualTo(dev.payorch.core.StatusAnswer.UNAVAILABLE);
  }

  @Test
  void refundAndVoidSendTheReversalIdAsTheIdempotencyKey() {
    UUID reversal = UUID.randomUUID();
    UUID charge = UUID.randomUUID();
    wm.stubFor(
        post("/gateways/alpha/refunds")
            .willReturn(aResponse().withStatus(201).withBody("{\"status\":\"succeeded\"}")));
    wm.stubFor(
        post("/gateways/alpha/voids")
            .willReturn(aResponse().withStatus(201).withBody("{\"status\":\"voided\"}")));
    assertThat(client.refund(new ReversalCommand(reversal, charge, 10_000)))
        .isEqualTo(new ReversalResult.Done());
    assertThat(client.voidCharge(new ReversalCommand(reversal, charge, 10_000)))
        .isEqualTo(new ReversalResult.Done());
    wm.verify(
        postRequestedFor(urlEqualTo("/gateways/alpha/refunds"))
            .withHeader("Idempotency-Key", equalTo(reversal.toString()))
            .withRequestBody(
                equalToJson("{\"charge_id\":\"" + charge + "\",\"amount_minor\":10000}")));
    wm.verify(
        postRequestedFor(urlEqualTo("/gateways/alpha/voids"))
            .withRequestBody(equalToJson("{\"charge_id\":\"" + charge + "\"}")));
  }

  @Test
  void aReversalThatTimesOutIsUnknown() {
    wm.stubFor(
        post("/gateways/alpha/refunds")
            .willReturn(aResponse().withStatus(201).withFixedDelay(2000).withBody("{}")));
    assertThat(client.refund(new ReversalCommand(UUID.randomUUID(), UUID.randomUUID(), 1)))
        .isInstanceOf(ReversalResult.Unknown.class);
  }
}
