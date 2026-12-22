package dev.payorch.api;

import static dev.payorch.engine.testing.PostgresTestBase.JDBC;
import static dev.payorch.engine.testing.PostgresTestBase.MERCHANT;
import static dev.payorch.engine.testing.PostgresTestBase.POSTGRES;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.payorch.api.idempotency.IdempotencyRepository;
import dev.payorch.api.payment.CreatePaymentRequest;
import dev.payorch.api.payment.PaymentService;
import dev.payorch.core.GatewayResult;
import dev.payorch.engine.GatewayClients;
import dev.payorch.engine.PaymentDriver;
import dev.payorch.engine.PaymentRepository;
import dev.payorch.engine.testing.Gateways;
import dev.payorch.engine.testing.ScriptedGateway;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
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
import org.springframework.transaction.support.TransactionTemplate;

/** The public API end to end: auth, validation, idempotency, and the failure semantics. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PaymentsApiIT {

  static final String KEY = "Bearer test_key_dev_merchant_1";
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
    r.add("spring.flyway.enabled", () -> "false"); // PostgresTestBase migrates once
    r.add("payorch.idempotency.lease", () -> "30s");
  }

  @Autowired TestRestTemplate http;
  @Autowired Gateways gateways;
  @Autowired PaymentService service;
  @Autowired TransactionTemplate tx;
  @Autowired PaymentRepository payments;
  @Autowired IdempotencyRepository keys;
  ScriptedGateway gateway; // alpha: the first choice

  @BeforeEach
  void reset() {
    gateways.reset();
    gateway = gateways.alpha;
  }

  // ---- helpers -------------------------------------------------------------------------------

  static String body(String customerRef) {
    return "{\"amount_minor\":10000,\"currency\":\"INR\",\"method\":\"card\","
        + "\"instrument\":\"411111\",\"customer_ref\":\""
        + customerRef
        + "\"}";
  }

  static String ref() {
    return "ref-" + UUID.randomUUID();
  }

  ResponseEntity<String> post(String idempotencyKey, String json) {
    return post(KEY, idempotencyKey, json);
  }

  ResponseEntity<String> post(String auth, String idempotencyKey, String json) {
    HttpHeaders h = new HttpHeaders();
    h.setContentType(MediaType.APPLICATION_JSON);
    if (auth != null) h.set("Authorization", auth);
    if (idempotencyKey != null) h.set("Idempotency-Key", idempotencyKey);
    return http.exchange("/v1/payments", HttpMethod.POST, new HttpEntity<>(json, h), String.class);
  }

  ResponseEntity<String> get(String auth, String id) {
    HttpHeaders h = new HttpHeaders();
    if (auth != null) h.set("Authorization", auth);
    return http.exchange("/v1/payments/" + id, HttpMethod.GET, new HttpEntity<>(h), String.class);
  }

  static JsonNode json(ResponseEntity<String> r) throws Exception {
    return JSON.readTree(r.getBody());
  }

  static int paymentsWithRef(String ref) {
    return JDBC.queryForObject(
        "select count(*) from payments where customer_ref = ?", Integer.class, ref);
  }

  static int outbox(String paymentId, String type) {
    return JDBC.queryForObject(
        "select count(*) from outbox_events where aggregate_id = ?::uuid and event_type = ?",
        Integer.class,
        paymentId,
        type);
  }

  // ---- auth and validation -------------------------------------------------------------------

  @Test
  void rejectsMissingOrWrongApiKey() {
    assertThat(post(null, "k-" + UUID.randomUUID(), body(ref())).getStatusCode().value())
        .isEqualTo(401);
    assertThat(post("Bearer nope", "k-" + UUID.randomUUID(), body(ref())).getStatusCode().value())
        .isEqualTo(401);
    assertThat(get(null, UUID.randomUUID().toString()).getStatusCode().value()).isEqualTo(401);
    assertThat(gateway.calls).isEmpty();
  }

  @Test
  void requiresAnIdempotencyKey() throws Exception {
    ResponseEntity<String> r = post(KEY, null, body(ref()));
    assertThat(r.getStatusCode().value()).isEqualTo(400);
    assertThat(json(r).at("/error/code").asText()).isEqualTo("missing_idempotency_key");
  }

  @Test
  void invalidBodiesAreRejectedWithoutConsumingTheKey() throws Exception {
    String key = "k-" + UUID.randomUUID();
    String ref = ref();
    for (String bad :
        List.of(
            "{}",
            "not json",
            body(ref).replace("10000", "0"),
            body(ref).replace("INR", "inr"),
            body(ref).replace("card", "cheque"),
            body(ref).replace("}", ",\"surprise\":1}"))) {
      ResponseEntity<String> r = post(key, bad);
      assertThat(r.getStatusCode().value()).as(bad).isEqualTo(400);
      assertThat(json(r).at("/error/code").asText()).isEqualTo("validation_error");
    }
    assertThat(gateway.calls).isEmpty();
    // The same key is still free to use for a valid request.
    assertThat(post(key, body(ref)).getStatusCode().value()).isEqualTo(201);
  }

  // ---- the happy path and the plain failures -------------------------------------------------

  @Test
  void aSuccessfulPaymentIsCapturedAndReadable() throws Exception {
    String ref = ref();
    ResponseEntity<String> r = post("k-" + UUID.randomUUID(), body(ref));
    assertThat(r.getStatusCode().value()).isEqualTo(201);
    JsonNode p = json(r);
    assertThat(p.get("state").asText()).isEqualTo("captured");
    assertThat(p.get("customer_ref").asText()).isEqualTo(ref);
    assertThat(p.at("/attempts/0/state").asText()).isEqualTo("succeeded");
    assertThat(p.at("/attempts/0/gateway").asText()).isEqualTo("alpha");

    assertThat(gateway.calls).hasSize(1);
    // The attempt id is the gateway idempotency key; the customer_ref travels as the reference.
    assertThat(gateway.calls.get(0).attemptId().toString())
        .isEqualTo(p.at("/attempts/0/id").asText());
    assertThat(gateway.calls.get(0).reference()).isEqualTo(ref);
    assertThat(outbox(p.get("id").asText(), "payment.created")).isEqualTo(1);
    assertThat(outbox(p.get("id").asText(), "payment.captured")).isEqualTo(1);

    ResponseEntity<String> got = get(KEY, p.get("id").asText());
    assertThat(got.getStatusCode().value()).isEqualTo(200);
    assertThat(json(got).get("state").asText()).isEqualTo("captured");
  }

  @Test
  void aPaymentBelongsToItsMerchant() throws Exception {
    String hash =
        HexFormat.of()
            .formatHex(
                MessageDigest.getInstance("SHA-256")
                    .digest("other_key".getBytes(StandardCharsets.UTF_8)));
    JDBC.update(
        "INSERT INTO merchants (id, name, api_key_hash, webhook_signing_secret) VALUES (?, 'Other', ?, 's') ON CONFLICT DO NOTHING",
        UUID.randomUUID(),
        hash);
    String id = json(post("k-" + UUID.randomUUID(), body(ref()))).get("id").asText();
    assertThat(get("Bearer other_key", id).getStatusCode().value()).isEqualTo(404);
    assertThat(get(KEY, UUID.randomUUID().toString()).getStatusCode().value()).isEqualTo(404);
    assertThat(get(KEY, "not-a-uuid").getStatusCode().value()).isEqualTo(404);
  }

  @Test
  void aHardDeclineEndsThePaymentWithoutFailover() throws Exception {
    gateway.behaviour = c -> new GatewayResult.Declined("insufficient_funds");
    JsonNode p = json(post("k-" + UUID.randomUUID(), body(ref())));
    assertThat(p.get("state").asText()).isEqualTo("failed");
    assertThat(p.get("failure_reason").asText()).isEqualTo("declined");
    assertThat(p.at("/attempts/0/state").asText()).isEqualTo("declined");
    assertThat(gateway.calls).hasSize(1);
    assertThat(gateways.beta.calls).isEmpty(); // a hard decline never fails over
  }

  @Test
  void aDefiniteGatewayFailureFailsOverToTheNextGatewayAndTheMerchantNeverSeesIt()
      throws Exception {
    gateways.alpha.behaviour =
        c -> new GatewayResult.Failed(GatewayResult.Failed.Kind.SOFT, "rate_limited");
    JsonNode p = json(post("k-" + UUID.randomUUID(), body(ref())));
    assertThat(p.get("state").asText()).isEqualTo("captured");
    assertThat(p.at("/attempts/0/gateway").asText()).isEqualTo("alpha");
    assertThat(p.at("/attempts/0/state").asText()).isEqualTo("failed");
    assertThat(p.at("/attempts/1/gateway").asText()).isEqualTo("beta");
    assertThat(p.at("/attempts/1/state").asText()).isEqualTo("succeeded");
    assertThat(gateways.alpha.calls).hasSize(1);
    assertThat(gateways.beta.calls).hasSize(1);
    assertThat(gateways.gamma.calls).isEmpty();
  }

  @Test
  void whenEveryGatewayFailsDefinitelyThePaymentFailsAfterAtMostThreeAttempts() throws Exception {
    for (var g : List.of(gateways.alpha, gateways.beta, gateways.gamma)) {
      g.behaviour = c -> new GatewayResult.Failed(GatewayResult.Failed.Kind.SOFT, "rate_limited");
    }
    JsonNode p = json(post("k-" + UUID.randomUUID(), body(ref())));
    assertThat(p.get("state").asText()).isEqualTo("failed");
    assertThat(p.get("failure_reason").asText()).isEqualTo("no_gateway_available");
    assertThat(p.get("attempts")).hasSize(3);
    assertThat(gateways.alpha.calls).hasSize(1);
    assertThat(gateways.beta.calls).hasSize(1);
    assertThat(gateways.gamma.calls).hasSize(1);
  }

  @Test
  void aCurrencyNoGatewaySupportsFailsWithoutCallingAnyone() throws Exception {
    JsonNode p = json(post("k-" + UUID.randomUUID(), body(ref()).replace("INR", "USD")));
    assertThat(p.get("state").asText()).isEqualTo("failed");
    assertThat(p.get("failure_reason").asText()).isEqualTo("no_gateway_available");
    assertThat(gateway.calls).isEmpty();
  }

  @Test
  void aTimeoutIsNotAFailure_theAttemptIsUnknownAndNobodyIsCalledTwice() throws Exception {
    gateway.behaviour = c -> new GatewayResult.Unknown("SocketTimeoutException");
    ResponseEntity<String> r = post("k-" + UUID.randomUUID(), body(ref()));
    assertThat(r.getStatusCode().value()).isEqualTo(202);
    JsonNode p = json(r);
    assertThat(p.get("state").asText()).isEqualTo("resolving");
    assertThat(p.at("/attempts/0/state").asText()).isEqualTo("unknown");
    assertThat(gateway.calls).hasSize(1); // no blind retry...
    assertThat(gateways.beta.calls).isEmpty(); // ...and no failover while the charge is in doubt
    assertThat(outbox(p.get("id").asText(), "payment.resolving")).isEqualTo(1);
  }

  // ---- idempotency ---------------------------------------------------------------------------

  @Test
  void sameKeySameBodyReplaysTheStoredResponseWithoutTouchingTheGateway() throws Exception {
    String key = "k-" + UUID.randomUUID();
    String b = body(ref());
    ResponseEntity<String> first = post(key, b);
    ResponseEntity<String> second = post(key, b);
    assertThat(second.getStatusCode()).isEqualTo(first.getStatusCode());
    assertThat(second.getBody()).isEqualTo(first.getBody()); // byte-identical
    assertThat(second.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
    assertThat(first.getHeaders().getFirst("Idempotent-Replayed")).isNull();
    assertThat(gateway.calls).hasSize(1);
  }

  @Test
  void aReplayIsStillTheSameEvenIfWhitespaceAndFieldOrderDiffer() throws Exception {
    String key = "k-" + UUID.randomUUID();
    String ref = ref();
    ResponseEntity<String> first = post(key, body(ref));
    String reordered =
        "{ \"customer_ref\": \""
            + ref
            + "\", \"instrument\": \"411111\", \"method\": \"card\","
            + " \"currency\": \"INR\", \"amount_minor\": 10000 }";
    ResponseEntity<String> second = post(key, reordered);
    assertThat(second.getBody()).isEqualTo(first.getBody());
    assertThat(gateway.calls).hasSize(1);
  }

  @Test
  void sameKeyDifferentBodyIsRejected() throws Exception {
    String key = "k-" + UUID.randomUUID();
    post(key, body(ref()));
    ResponseEntity<String> r = post(key, body(ref()));
    assertThat(r.getStatusCode().value()).isEqualTo(422);
    assertThat(json(r).at("/error/code").asText()).isEqualTo("idempotency_key_reused");
    assertThat(gateway.calls).hasSize(1);
  }

  @Test
  void aDuplicateWhileTheFirstIsStillRunningGets409() throws Exception {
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
          return new GatewayResult.Success("gw_slow", 400);
        };
    String key = "k-" + UUID.randomUUID();
    String b = body(ref());
    ExecutorService pool = Executors.newSingleThreadExecutor();
    Future<ResponseEntity<String>> first = pool.submit(() -> post(key, b));
    assertThat(inGateway.await(10, TimeUnit.SECONDS)).isTrue();

    ResponseEntity<String> dup = post(key, b);
    assertThat(dup.getStatusCode().value()).isEqualTo(409);
    assertThat(json(dup).at("/error/code").asText()).isEqualTo("request_in_progress");

    release.countDown();
    assertThat(first.get(20, TimeUnit.SECONDS).getStatusCode().value()).isEqualTo(201);
    assertThat(post(key, b).getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
    assertThat(gateway.calls).hasSize(1);
    pool.shutdown();
  }

  @Test
  void twentyParallelIdenticalRequestsMakeOnePaymentAndOneGatewayCall() throws Exception {
    gateway.behaviour =
        c -> {
          try {
            Thread.sleep(150); // keep the first one in flight so the others really overlap
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          return new GatewayResult.Success("gw_p", 400);
        };
    String key = "k-" + UUID.randomUUID();
    String ref = ref();
    String b = body(ref);
    int n = 20;
    ExecutorService pool = Executors.newFixedThreadPool(n);
    CountDownLatch go = new CountDownLatch(1);
    List<Future<ResponseEntity<String>>> futures = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      futures.add(
          pool.submit(() -> {
            go.await();
            return post(key, b);
          }));
    }
    go.countDown();
    List<ResponseEntity<String>> responses = new ArrayList<>();
    for (Future<ResponseEntity<String>> f : futures) responses.add(f.get(30, TimeUnit.SECONDS));
    pool.shutdown();

    assertThat(paymentsWithRef(ref)).isEqualTo(1);
    assertThat(gateway.calls).hasSize(1);
    String realBody = null;
    for (ResponseEntity<String> r : responses) {
      int s = r.getStatusCode().value();
      assertThat(s).as(r.getBody()).isIn(201, 409);
      if (s == 201) {
        if (realBody == null) realBody = r.getBody();
        assertThat(r.getBody()).isEqualTo(realBody); // replays are identical to the original
      }
    }
    assertThat(realBody).isNotNull();
    // After it finished, a retry gets the stored answer.
    assertThat(post(key, b).getBody()).isEqualTo(realBody);
    assertThat(gateway.calls).hasSize(1);
  }

  @Test
  void crashMidAttemptThenALaterRetryResolvesInsteadOfCallingTheGatewayAgain() throws Exception {
    gateway.behaviour =
        c -> {
          throw new ScriptedGateway.ProcessCrash();
        };
    String key = "k-" + UUID.randomUUID();
    String ref = ref();
    String b = body(ref);
    assertThat(post(key, b).getStatusCode().is5xxServerError()).isTrue(); // the "process died"
    assertThat(gateway.calls).hasSize(1);
    // The client retries immediately: the dead request's lease has not expired yet.
    assertThat(post(key, b).getStatusCode().value()).isEqualTo(409);

    // Time passes: the lease runs out.
    JDBC.update(
        "update idempotency_keys set locked_until = now() - interval '1 second' where idempotency_key = ?",
        key);
    gateway.behaviour = c -> new GatewayResult.Success("must_not_be_called", 0);
    ResponseEntity<String> r = post(key, b);

    assertThat(r.getStatusCode().value()).isEqualTo(202);
    JsonNode p = json(r);
    assertThat(p.get("state").asText()).isEqualTo("resolving"); // we do not know if it charged
    assertThat(p.at("/attempts/0/state").asText()).isEqualTo("unknown");
    assertThat(gateway.calls).hasSize(1); // the takeover did NOT call the gateway again
    assertThat(paymentsWithRef(ref)).isEqualTo(1);
  }

  /**
   * The process dies after accepting the payment (key claimed, payment stored) and before its first
   * routing step. Nobody was charged and no attempt exists, so the retry simply starts the payment.
   */
  @Test
  void crashRightAfterAcceptingThenALaterRetryFinishesTheSamePayment() {
    PaymentDriver dies =
        new PaymentDriver(null, null, null, null, null, null, null, null, 3, () -> 0) {
          @Override
          public void drive(UUID paymentId, long budgetMs) {
            throw new ScriptedGateway.ProcessCrash();
          }
        };
    PaymentService dyingService = new PaymentService(tx, JDBC, payments, keys, dies, 10_000);
    String key = "k-" + UUID.randomUUID();
    String ref = ref();
    var request =
        new CreatePaymentRequest(10_000L, "INR", "card", "411111", ref, java.util.Map.of());
    assertThatThrownBy(() -> dyingService.create(MERCHANT, key, "hash", request))
        .isInstanceOf(ScriptedGateway.ProcessCrash.class);
    assertThat(gateway.calls).isEmpty();
    assertThat(paymentsWithRef(ref)).isEqualTo(1); // accepted, so it must not be forgotten

    JDBC.update(
        "update idempotency_keys set locked_until = now() - interval '1 second' where idempotency_key = ?",
        key);
    var answer = service.create(MERCHANT, key, "hash", request);

    assertThat(answer.status()).isEqualTo(201);
    assertThat(answer.body()).contains("\"state\":\"captured\"");
    assertThat(gateway.calls).hasSize(1);
    assertThat(paymentsWithRef(ref)).isEqualTo(1);
  }
}
