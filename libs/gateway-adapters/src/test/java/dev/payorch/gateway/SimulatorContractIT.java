package dev.payorch.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import dev.payorch.core.GatewayResult;
import dev.payorch.core.GatewayResult.Failed;
import dev.payorch.core.Money;
import dev.payorch.core.PaymentMethod;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

/** Contract test: the adapter against the real simulator (built from simulator/Dockerfile). */
class SimulatorContractIT {

  static GenericContainer<?> simulator =
      new GenericContainer<>("payorch-simulator:test")
          .withExposedPorts(4000)
          .waitingFor(Wait.forHttp("/health").forStatusCode(200));
  static String base;
  static final HttpClient HTTP = HttpClient.newHttpClient();
  static GatewayClient client;

  @BeforeAll
  static void start() {
    simulator.start();
    base = "http://" + simulator.getHost() + ":" + simulator.getMappedPort(4000);
    client =
        new SimulatedGatewayClient(
            "alpha", base + "/gateways/alpha", Duration.ofSeconds(2), Duration.ofMillis(600));
  }

  @AfterAll
  static void stop() {
    simulator.stop();
  }

  @AfterEach
  void reset() throws Exception {
    HTTP.send(
        HttpRequest.newBuilder(URI.create(base + "/sim/reset"))
            .POST(HttpRequest.BodyPublishers.noBody())
            .build(),
        HttpResponse.BodyHandlers.discarding());
  }

  private static void patchAlpha(String json) throws Exception {
    var res =
        HTTP.send(
            HttpRequest.newBuilder(URI.create(base + "/sim/gateways/alpha/config"))
                .header("content-type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(json))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertThat(res.statusCode()).as(res.body()).isEqualTo(200);
  }

  private static ChargeCommand command(UUID id) {
    return new ChargeCommand(
        id, Money.of(10_000, "INR"), PaymentMethod.CARD, "411111", "ord-" + id);
  }

  private static final String FAST = "\"latency\":{\"p50Ms\":1,\"p99Ms\":2}";

  @Test
  void success() throws Exception {
    patchAlpha("{\"methods\":{\"card\":{\"successRate\":1,\"timeoutProb\":0," + FAST + "}}}");
    var result = client.charge(command(UUID.randomUUID()));
    assertThat(result).isInstanceOf(GatewayResult.Success.class);
    assertThat(((GatewayResult.Success) result).feeMinor())
        .isEqualTo(400); // 2.00% of 10000 + 200 fixed
  }

  @Test
  void hardDecline() throws Exception {
    patchAlpha(
        "{\"methods\":{\"card\":{\"successRate\":0,\"declineShare\":1,\"timeoutProb\":0,"
            + FAST
            + "}}}");
    assertThat(client.charge(command(UUID.randomUUID())))
        .isInstanceOf(GatewayResult.Declined.class);
  }

  @Test
  void gatewayErrorIs5xxSoUnknown() throws Exception {
    patchAlpha(
        "{\"methods\":{\"card\":{\"successRate\":0,\"declineShare\":0,\"timeoutProb\":0,"
            + FAST
            + "}}}");
    assertThat(client.charge(command(UUID.randomUUID()))).isInstanceOf(GatewayResult.Unknown.class);
  }

  @Test
  void bankOutageIsUnknownToo() throws Exception {
    patchAlpha("{\"methods\":{\"card\":{\"outageBanks\":[\"nimbus\"]," + FAST + "}}}");
    assertThat(client.charge(command(UUID.randomUUID()))).isInstanceOf(GatewayResult.Unknown.class);
  }

  @Test
  void rateLimitIsSoftFailure() throws Exception {
    patchAlpha(
        "{\"methods\":{\"card\":{\"successRate\":1,\"timeoutProb\":0,\"rateLimit\":{\"rps\":0.01,\"burst\":1},"
            + FAST
            + "}}}");
    assertThat(client.charge(command(UUID.randomUUID()))).isInstanceOf(GatewayResult.Success.class);
    assertThat(client.charge(command(UUID.randomUUID())))
        .isEqualTo(new Failed(Failed.Kind.SOFT, "rate_limited"));
  }

  @Test
  void unsupportedMethodIsConfigFailure() throws Exception {
    patchAlpha("{\"methods\":{\"card\":{\"supported\":false}}}");
    assertThat(client.charge(command(UUID.randomUUID())))
        .isEqualTo(new Failed(Failed.Kind.CONFIG, "unsupported_method"));
  }

  @Test
  void lostRequestIsUnknownAndNothingWasCharged() throws Exception {
    patchAlpha(
        "{\"timeoutMode\":\"reset\",\"methods\":{\"card\":{\"timeoutProb\":1,\"successRate\":1}}}");
    UUID id = UUID.randomUUID();
    assertThat(client.charge(command(id))).isInstanceOf(GatewayResult.Unknown.class);
    var status =
        HTTP.send(
            HttpRequest.newBuilder(URI.create(base + "/gateways/alpha/charges/" + id))
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertThat(status.statusCode()).isEqualTo(404);
  }

  @Test
  void ghostSuccessLooksUnknownButRetryingTheSameAttemptNeverChargesTwice() throws Exception {
    patchAlpha(
        "{\"timeoutHangMs\":3000,\"methods\":{\"card\":{\"ghostProb\":1,\"timeoutProb\":0,\"successRate\":1}}}");
    UUID id = UUID.randomUUID();
    assertThat(client.charge(command(id)))
        .isInstanceOf(GatewayResult.Unknown.class); // response lost
    // The truth: it was charged.
    var status =
        HTTP.send(
            HttpRequest.newBuilder(URI.create(base + "/gateways/alpha/charges/" + id))
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertThat(status.body()).contains("\"status\":\"succeeded\"");
    // Same attempt id again: the gateway replays the SAME charge instead of making a new one.
    assertThat(client.charge(command(id))).isInstanceOf(GatewayResult.Success.class);
    var truth =
        HTTP.send(
            HttpRequest.newBuilder(URI.create(base + "/sim/ground-truth/summary")).GET().build(),
            HttpResponse.BodyHandlers.ofString());
    assertThat(truth.body()).contains("\"charges\":1");
  }

  @Test
  void statusMatchesWhatActuallyHappened() throws Exception {
    patchAlpha("{\"methods\":{\"card\":{\"successRate\":1,\"timeoutProb\":0," + FAST + "}}}");
    UUID ok = UUID.randomUUID();
    client.charge(command(ok));
    assertThat(client.status(ok).answer()).isEqualTo(dev.payorch.core.StatusAnswer.SUCCEEDED);
    assertThat(client.status(UUID.randomUUID()).answer())
        .isEqualTo(dev.payorch.core.StatusAnswer.NOT_FOUND);

    patchAlpha(
        "{\"methods\":{\"card\":{\"successRate\":0,\"declineShare\":1,\"timeoutProb\":0,"
            + FAST
            + "}}}");
    UUID declined = UUID.randomUUID();
    client.charge(command(declined));
    assertThat(client.status(declined).answer()).isEqualTo(dev.payorch.core.StatusAnswer.DECLINED);

    patchAlpha(
        "{\"methods\":{\"card\":{\"successRate\":0,\"declineShare\":0,\"timeoutProb\":0,"
            + FAST
            + "}}}");
    UUID failed = UUID.randomUUID();
    client.charge(command(failed));
    assertThat(client.status(failed).answer()).isEqualTo(dev.payorch.core.StatusAnswer.FAILED);
  }

  @Test
  void statusSeesAGhostSuccessAndAStatusApiOutageTellsUsNothing() throws Exception {
    patchAlpha(
        "{\"timeoutHangMs\":3000,\"methods\":{\"card\":{\"ghostProb\":1,\"timeoutProb\":0,\"successRate\":1}}}");
    UUID id = UUID.randomUUID();
    assertThat(client.charge(command(id))).isInstanceOf(GatewayResult.Unknown.class);
    assertThat(client.status(id).answer()).isEqualTo(dev.payorch.core.StatusAnswer.SUCCEEDED);
    patchAlpha("{\"methods\":{\"card\":{\"statusApiErrorRate\":1}}}");
    assertThat(client.status(id).answer()).isEqualTo(dev.payorch.core.StatusAnswer.UNAVAILABLE);
  }

  @Test
  void voidOnTheSameDayThenRefundIsRefusedAndReplaysAreIdempotent() throws Exception {
    patchAlpha("{\"methods\":{\"card\":{\"successRate\":1,\"timeoutProb\":0," + FAST + "}}}");
    UUID charge = UUID.randomUUID();
    client.charge(command(charge));
    UUID rev = UUID.randomUUID();
    assertThat(client.voidCharge(new ReversalCommand(rev, charge, 10_000)))
        .isEqualTo(new ReversalResult.Done());
    assertThat(client.voidCharge(new ReversalCommand(rev, charge, 10_000)))
        .isEqualTo(new ReversalResult.Done()); // same key: replay
    assertThat(client.refund(new ReversalCommand(UUID.randomUUID(), charge, 10_000)))
        .isInstanceOf(ReversalResult.Rejected.class); // already voided
  }

  @Test
  void refundCannotExceedTheCapture() throws Exception {
    patchAlpha("{\"methods\":{\"card\":{\"successRate\":1,\"timeoutProb\":0," + FAST + "}}}");
    UUID charge = UUID.randomUUID();
    client.charge(command(charge));
    assertThat(client.refund(new ReversalCommand(UUID.randomUUID(), charge, 10_000)))
        .isInstanceOfSatisfying(
            ReversalResult.Done.class,
            done -> assertThat(done.gatewayRef()).startsWith("alpha_rf_")); // kept on our refund
    assertThat(client.refund(new ReversalCommand(UUID.randomUUID(), charge, 1)))
        .isEqualTo(new ReversalResult.Rejected("refund_exceeds_captured"));
  }

  @Test
  void theSettlementReportIsReadable_andCarriesOurRefundId_andFeesMatchTheStatusApi()
      throws Exception {
    patchAlpha("{\"methods\":{\"card\":{\"successRate\":1,\"timeoutProb\":0," + FAST + "}}}");
    java.time.LocalDate before = java.time.LocalDate.now(java.time.ZoneOffset.UTC);
    UUID charge = UUID.randomUUID();
    UUID refund = UUID.randomUUID();
    client.charge(command(charge));
    client.refund(new ReversalCommand(refund, charge, 2_500));
    var rows = new java.util.ArrayList<>(client.settlement(before).rows());
    if (rows.size() < 2) rows.addAll(client.settlement(before.plusDays(1)).rows()); // midnight
    assertThat(rows)
        .extracting(
            r -> r.type() + " " + r.chargeId() + " " + r.reversalId() + " " + r.amountMinor())
        .containsExactlyInAnyOrder(
            "charge " + charge + "  10000", "refund " + charge + " " + refund + " 2500");
    assertThat(client.status(charge).feeMinor())
        .isPositive()
        .isEqualTo(
            rows.stream()
                .filter(r -> r.type().equals("charge"))
                .findFirst()
                .orElseThrow()
                .feeMinor());
  }
}
