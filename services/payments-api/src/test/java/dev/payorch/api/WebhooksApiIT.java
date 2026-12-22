package dev.payorch.api;

import static dev.payorch.engine.testing.PostgresTestBase.JDBC;
import static dev.payorch.engine.testing.PostgresTestBase.POSTGRES;
import static dev.payorch.engine.testing.PostgresTestBase.paymentWithAttempt;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.payorch.core.GatewayResult;
import dev.payorch.engine.GatewayClients;
import dev.payorch.engine.testing.Gateways;
import dev.payorch.engine.testing.ScriptedGateway;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Inbound gateway webhooks: signatures, dedupe, ordering against the HTTP response, conflicts. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class WebhooksApiIT {

  static final String SECRET = "whsec_alpha_dev";
  static final ObjectMapper JSON = new ObjectMapper();

  @TestConfiguration
  static class Fakes {
    @Bean
    Gateways gateways() {
      return new Gateways();
    }

    @Bean
    @Primary
    GatewayClients fakeGatewayClients(Gateways g) {
      return g.clients();
    }
  }

  @DynamicPropertySource
  static void props(DynamicPropertyRegistry r) {
    r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
    r.add("spring.datasource.username", POSTGRES::getUsername);
    r.add("spring.datasource.password", POSTGRES::getPassword);
    // No Redis on purpose: routing falls back to static priority, so alpha is always first.
    r.add("spring.data.redis.port", () -> "1");
    r.add("spring.flyway.enabled", () -> "false");
  }

  @Autowired TestRestTemplate http;
  @Autowired Gateways gateways;
  ScriptedGateway gateway; // alpha: the first choice

  @BeforeEach
  void reset() {
    gateways.reset();
    gateway = gateways.alpha;
  }

  // ---- helpers -------------------------------------------------------------------------------

  static String sign(String body, String secret) throws Exception {
    Mac mac = Mac.getInstance("HmacSHA256");
    mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
    return "sha256=" + HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
  }

  static String event(String eventId, String type, UUID attemptId, long amount) {
    return "{\"event_id\":\""
        + eventId
        + "\",\"type\":\""
        + type
        + "\",\"created_at\":\"2026-01-01T00:00:00Z\","
        + "\"data\":{\"id\":\""
        + attemptId
        + "\",\"reference\":\"r\",\"status\":\"x\",\"gateway_ref\":\"gw_9\","
        + "\"amount_minor\":"
        + amount
        + ",\"fee_minor\":400,\"currency\":\"INR\",\"method\":\"card\"}}";
  }

  static String eventId() {
    return "evt_" + UUID.randomUUID();
  }

  ResponseEntity<String> deliver(String gatewayName, String body, String signature) {
    HttpHeaders h = new HttpHeaders();
    h.setContentType(MediaType.APPLICATION_JSON);
    if (signature != null) h.set("X-Signature", signature);
    return http.exchange(
        "/v1/gateways/" + gatewayName + "/webhooks",
        HttpMethod.POST,
        new HttpEntity<>(body, h),
        String.class);
  }

  ResponseEntity<String> deliver(String body) throws Exception {
    return deliver("alpha", body, sign(body, SECRET));
  }

  static String resultOf(ResponseEntity<String> r) throws Exception {
    return JSON.readTree(r.getBody()).get("result").asText();
  }

  static String paymentState(UUID p) {
    return JDBC.queryForObject("select state from payments where id = ?", String.class, p);
  }

  static String attemptState(UUID a) {
    return JDBC.queryForObject("select state from payment_attempts where id = ?", String.class, a);
  }

  static int storedEvents(String eventId) {
    return JDBC.queryForObject(
        "select count(*) from inbound_webhook_events where event_id = ?", Integer.class, eventId);
  }

  static String storedResult(String eventId) {
    return JDBC.queryForObject(
        "select result from inbound_webhook_events where event_id = ?", String.class, eventId);
  }

  static int captures(UUID p) {
    return JDBC.queryForObject(
        "select count(*) from outbox_events where aggregate_id = ? and event_type = 'payment.captured'",
        Integer.class,
        p);
  }

  // ---- signature -------------------------------------------------------------------------------

  @Test
  void aForgedSignatureIsRejectedBeforeAnythingIsStored_andDoesNotBlockTheRealEvent()
      throws Exception {
    UUID[] ids = paymentWithAttempt("attempt_pending", "pending");
    String id = eventId();
    String body = event(id, "charge.succeeded", ids[1], 10_000);

    assertThat(deliver("alpha", body, sign(body, "wrong_secret")).getStatusCode().value())
        .isEqualTo(401);
    assertThat(deliver("alpha", body, null).getStatusCode().value()).isEqualTo(401);
    assertThat(deliver("alpha", body, "sha256=00").getStatusCode().value()).isEqualTo(401);
    assertThat(storedEvents(id)).isZero(); // a forger cannot burn an event id
    assertThat(paymentState(ids[0])).isEqualTo("attempt_pending");

    // The genuine delivery with the same event id still works afterwards.
    assertThat(resultOf(deliver(body))).isEqualTo("applied");
    assertThat(paymentState(ids[0])).isEqualTo("captured");
  }

  @Test
  void aTamperedBodyFailsTheSignature() throws Exception {
    UUID[] ids = paymentWithAttempt("attempt_pending", "pending");
    String body = event(eventId(), "charge.succeeded", ids[1], 10_000);
    String sig = sign(body, SECRET);
    assertThat(deliver("alpha", body.replace("10000", "1"), sig).getStatusCode().value())
        .isEqualTo(401);
    assertThat(paymentState(ids[0])).isEqualTo("attempt_pending");
  }

  @Test
  void unknownGatewayAndMalformedSignedBodies() throws Exception {
    String body = event(eventId(), "charge.succeeded", UUID.randomUUID(), 1);
    assertThat(deliver("nowhere", body, sign(body, SECRET)).getStatusCode().value()).isEqualTo(404);
    String junk = "{\"hello\":1}";
    assertThat(deliver("alpha", junk, sign(junk, SECRET)).getStatusCode().value()).isEqualTo(400);
    String notJson = "not json";
    assertThat(deliver("alpha", notJson, sign(notJson, SECRET)).getStatusCode().value())
        .isEqualTo(400);
  }

  // ---- duplicates ------------------------------------------------------------------------------

  @Test
  void aDuplicateEventIsAcknowledgedAndChangesNothing() throws Exception {
    UUID[] ids = paymentWithAttempt("attempt_pending", "pending");
    String id = eventId();
    String body = event(id, "charge.succeeded", ids[1], 10_000);
    assertThat(resultOf(deliver(body))).isEqualTo("applied");
    ResponseEntity<String> again = deliver(body);
    assertThat(again.getStatusCode().value()).isEqualTo(200);
    assertThat(resultOf(again)).isEqualTo("duplicate_event");
    assertThat(storedEvents(id)).isEqualTo(1);
    assertThat(captures(ids[0])).isEqualTo(1);
    assertThat(
            JDBC.queryForObject("select version from payments where id=?", Integer.class, ids[0]))
        .isEqualTo(1);
  }

  @Test
  void tenConcurrentCopiesOfOneEventApplyExactlyOnce() throws Exception {
    UUID[] ids = paymentWithAttempt("attempt_pending", "pending");
    String id = eventId();
    String body = event(id, "charge.succeeded", ids[1], 10_000);
    String sig = sign(body, SECRET);
    ExecutorService pool = Executors.newFixedThreadPool(10);
    CountDownLatch go = new CountDownLatch(1);
    List<Future<ResponseEntity<String>>> fs = new ArrayList<>();
    for (int i = 0; i < 10; i++)
      fs.add(
          pool.submit(() -> {
            go.await();
            return deliver("alpha", body, sig);
          }));
    go.countDown();
    int applied = 0;
    for (Future<ResponseEntity<String>> f : fs) {
      ResponseEntity<String> r = f.get(30, TimeUnit.SECONDS);
      assertThat(r.getStatusCode().value()).isEqualTo(200);
      if (resultOf(r).equals("applied")) applied++;
    }
    pool.shutdown();
    assertThat(applied).isEqualTo(1);
    assertThat(storedEvents(id)).isEqualTo(1);
    assertThat(captures(ids[0])).isEqualTo(1);
    assertThat(paymentState(ids[0])).isEqualTo("captured");
  }

  // ---- ordering against the HTTP response
  // --------------------------------------------------------

  @Test
  void webhookArrivesBeforeTheHttpResponse() throws Exception {
    CountDownLatch inGateway = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    gateway.behaviour =
        c -> {
          inGateway.countDown();
          try {
            release.await(20, TimeUnit.SECONDS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          return new GatewayResult.Unknown("SocketTimeoutException"); // the response is "lost"
        };
    String ref = "ref-" + UUID.randomUUID();
    ExecutorService pool = Executors.newSingleThreadExecutor();
    Future<ResponseEntity<String>> request = pool.submit(() -> createPayment(ref));
    assertThat(inGateway.await(10, TimeUnit.SECONDS)).isTrue();
    UUID attempt = gateway.calls.get(0).attemptId();

    assertThat(resultOf(deliver(event(eventId(), "charge.succeeded", attempt, 10_000))))
        .isEqualTo("applied");
    release.countDown(); // now the client-side call "times out"

    JsonNode p = JSON.readTree(request.get(20, TimeUnit.SECONDS).getBody());
    pool.shutdown();
    assertThat(p.get("state").asText()).isEqualTo("captured"); // the late "unknown" did not undo it
    assertThat(p.at("/attempts/0/state").asText()).isEqualTo("succeeded");
    assertThat(captures(UUID.fromString(p.get("id").asText()))).isEqualTo(1);
    assertThat(gateway.calls).hasSize(1);
  }

  @Test
  void webhookArrivesAfterTheHttpResponse() throws Exception {
    JsonNode p = JSON.readTree(createPayment("ref-" + UUID.randomUUID()).getBody());
    UUID payment = UUID.fromString(p.get("id").asText());
    UUID attempt = UUID.fromString(p.at("/attempts/0/id").asText());
    assertThat(p.get("state").asText()).isEqualTo("captured");

    assertThat(resultOf(deliver(event(eventId(), "charge.succeeded", attempt, 10_000))))
        .isEqualTo("duplicate");
    assertThat(paymentState(payment)).isEqualTo("captured");
    assertThat(captures(payment)).isEqualTo(1);
  }

  ResponseEntity<String> createPayment(String ref) {
    HttpHeaders h = new HttpHeaders();
    h.setContentType(MediaType.APPLICATION_JSON);
    h.set("Authorization", "Bearer test_key_dev_merchant_1");
    h.set("Idempotency-Key", "k-" + UUID.randomUUID());
    String body =
        "{\"amount_minor\":10000,\"currency\":\"INR\",\"method\":\"card\",\"instrument\":\"411111\",\"customer_ref\":\""
            + ref
            + "\"}";
    return http.exchange("/v1/payments", HttpMethod.POST, new HttpEntity<>(body, h), String.class);
  }

  // ---- resolving payments
  // --------------------------------------------------------------------------

  @Test
  void aSuccessWebhookResolvesAResolvingPayment() throws Exception {
    UUID[] ids = paymentWithAttempt("resolving", "unknown");
    assertThat(resultOf(deliver(event(eventId(), "charge.succeeded", ids[1], 10_000))))
        .isEqualTo("applied");
    assertThat(paymentState(ids[0])).isEqualTo("captured");
    assertThat(attemptState(ids[1])).isEqualTo("succeeded");
  }

  @Test
  void aFailedWebhookConfirmsNotChargedSoThePaymentFailsOverToTheNextGateway() throws Exception {
    UUID[] ids = paymentWithAttempt("resolving", "unknown");
    assertThat(resultOf(deliver(event(eventId(), "charge.failed", ids[1], 10_000))))
        .isEqualTo("applied");
    assertThat(attemptState(ids[1])).isEqualTo("failed");
    assertThat(gateways.beta.calls).hasSize(1); // confirmed not charged: now it may move on
    assertThat(paymentState(ids[0])).isEqualTo("captured");
    assertThat(
            JDBC.queryForObject(
                "select gateway from payment_attempts where payment_id = ? and attempt_no = 2",
                String.class,
                ids[0]))
        .isEqualTo("beta");
    assertThat(gateways.alpha.calls).isEmpty();
  }

  @Test
  void aDeclinedWebhookEndsAResolvingPayment() throws Exception {
    UUID[] ids = paymentWithAttempt("resolving", "unknown");
    assertThat(resultOf(deliver(event(eventId(), "charge.declined", ids[1], 10_000))))
        .isEqualTo("applied");
    assertThat(paymentState(ids[0])).isEqualTo("failed");
    assertThat(attemptState(ids[1])).isEqualTo("declined");
  }

  // ---- things that should not apply
  // -------------------------------------------------------------------

  @Test
  void aSuccessForADeclinedAttemptIsALateSuccess_paymentUnchanged_reversalScheduled()
      throws Exception {
    UUID[] ids = paymentWithAttempt("attempt_pending", "pending");
    deliver(event(eventId(), "charge.declined", ids[1], 10_000));
    String id = eventId();
    ResponseEntity<String> r = deliver(event(id, "charge.succeeded", ids[1], 10_000));
    assertThat(r.getStatusCode().value()).isEqualTo(200);
    assertThat(resultOf(r)).isEqualTo("late_success");
    assertThat(storedResult(id)).isEqualTo("late_success");
    assertThat(paymentState(ids[0])).isEqualTo("failed"); // what the merchant was told stands
    assertThat(captures(ids[0])).isZero();
    assertThat(
            JDBC.queryForObject(
                "select count(*) from reversals where attempt_id = ? and state = 'pending'",
                Integer.class,
                ids[1]))
        .isEqualTo(1);
  }

  @Test
  void anUnknownAttemptIsAcknowledgedAndRecorded() throws Exception {
    String id = eventId();
    assertThat(resultOf(deliver(event(id, "charge.succeeded", UUID.randomUUID(), 10_000))))
        .isEqualTo("unknown_attempt");
    assertThat(storedResult(id)).isEqualTo("unknown_attempt");
  }

  @Test
  void anAmountMismatchIsRecordedButNotApplied() throws Exception {
    UUID[] ids = paymentWithAttempt("attempt_pending", "pending");
    String id = eventId();
    assertThat(resultOf(deliver(event(id, "charge.succeeded", ids[1], 9_999))))
        .isEqualTo("amount_mismatch");
    assertThat(storedResult(id)).isEqualTo("amount_mismatch");
    assertThat(paymentState(ids[0])).isEqualTo("attempt_pending");
  }

  @Test
  void refundVoidAndUnsupportedEventsAreStoredButNotActedOnYet() throws Exception {
    UUID[] ids = paymentWithAttempt("attempt_pending", "pending");
    String refund = eventId();
    assertThat(resultOf(deliver(event(refund, "refund.succeeded", ids[1], 10_000))))
        .isEqualTo("ignored");
    String voided = eventId();
    assertThat(resultOf(deliver(event(voided, "void.succeeded", ids[1], 10_000))))
        .isEqualTo("ignored");
    String odd = eventId();
    assertThat(resultOf(deliver(event(odd, "something.else", ids[1], 10_000))))
        .isEqualTo("unsupported_type");
    assertThat(storedResult(refund)).isEqualTo("ignored");
    assertThat(storedResult(odd)).isEqualTo("unsupported_type");
    assertThat(paymentState(ids[0])).isEqualTo("attempt_pending");
  }
}
