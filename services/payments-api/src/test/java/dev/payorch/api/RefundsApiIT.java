package dev.payorch.api;

import static dev.payorch.api.PaymentsApiIT.body;
import static dev.payorch.api.PaymentsApiIT.json;
import static dev.payorch.api.PaymentsApiIT.outbox;
import static dev.payorch.api.PaymentsApiIT.ref;
import static dev.payorch.engine.testing.PostgresTestBase.JDBC;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import dev.payorch.core.GatewayResult;
import dev.payorch.engine.testing.Gateways;
import dev.payorch.engine.testing.ScriptedGateway;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Asking for a refund: the money is reserved at once, exactly once, never beyond the capture. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PaymentsApiIT.Fakes.class)
class RefundsApiIT {
  static final String KEY = PaymentsApiIT.KEY;

  @DynamicPropertySource
  static void props(DynamicPropertyRegistry r) {
    PaymentsApiIT.props(r);
  }

  @Autowired TestRestTemplate http;
  @Autowired Gateways gateways;
  ScriptedGateway gateway;

  @BeforeEach
  void reset() {
    gateways.reset();
    gateway = gateways.alpha;
  }

  ResponseEntity<String> post(String idempotencyKey, String json) {
    HttpHeaders h = new HttpHeaders();
    h.setContentType(MediaType.APPLICATION_JSON);
    h.set("Authorization", KEY);
    h.set("Idempotency-Key", idempotencyKey);
    return http.exchange("/v1/payments", HttpMethod.POST, new HttpEntity<>(json, h), String.class);
  }

  JsonNode view(String id) throws Exception {
    HttpHeaders h = new HttpHeaders();
    h.set("Authorization", KEY);
    return json(
        http.exchange("/v1/payments/" + id, HttpMethod.GET, new HttpEntity<>(h), String.class));
  }

  static String key() {
    return "rk-" + UUID.randomUUID();
  }

  static String amount(long minor) {
    return "{\"amount_minor\":" + minor + "}";
  }

  /** A captured payment of 10,000. */
  String captured() throws Exception {
    JsonNode p = json(post(key(), body(ref())));
    assertThat(p.get("state").asText()).isEqualTo("captured");
    return p.get("id").asText();
  }

  ResponseEntity<String> refund(String auth, String paymentId, String key, String json) {
    HttpHeaders h = new HttpHeaders();
    h.setContentType(MediaType.APPLICATION_JSON);
    h.set("Authorization", auth);
    if (key != null) h.set("Idempotency-Key", key);
    return http.exchange(
        "/v1/payments/" + paymentId + "/refunds",
        HttpMethod.POST,
        new HttpEntity<>(json, h),
        String.class);
  }

  ResponseEntity<String> refund(String paymentId, String key, long minor) {
    return refund(KEY, paymentId, key, amount(minor));
  }

  static int refunds(String paymentId) {
    return JDBC.queryForObject(
        "select count(*) from refunds where payment_id = ?::uuid", Integer.class, paymentId);
  }

  static long reserved(String paymentId) {
    return JDBC.queryForObject(
        "select refund_reserved_minor from payments where id = ?::uuid", Long.class, paymentId);
  }

  static String code(ResponseEntity<String> r) throws Exception {
    return json(r).at("/error/code").asText();
  }

  @Test
  void aRefundIsAcceptedAsPending_booked_andVisibleOnThePayment() throws Exception {
    String p = captured();
    ResponseEntity<String> r = refund(p, key(), 3_000);
    assertThat(r.getStatusCode().value()).isEqualTo(202);
    assertThat(json(r).get("state").asText()).isEqualTo("pending");
    assertThat(json(r).get("amount_minor").asLong()).isEqualTo(3_000);
    assertThat(gateway.reversalCalls).as("the worker calls the gateway, not the request").isEmpty();

    JsonNode view = view(p);
    assertThat(view.get("state").asText()).isEqualTo("captured");
    assertThat(view.get("refunds")).hasSize(1);
    assertThat(view.at("/refunds/0/id")).isEqualTo(json(r).get("id"));
    assertThat(
            JDBC.queryForObject(
                "select count(*) from ledger_journals where payment_id = ?::uuid and event = 'refund_requested'",
                Integer.class,
                p))
        .isEqualTo(1);
    assertThat(outbox(p, "refund.created")).isEqualTo(1);
  }

  @Test
  void retryingTheSameRefundReturnsTheFirstOne() throws Exception {
    String p = captured();
    String k = key();
    ResponseEntity<String> first = refund(p, k, 3_000);
    ResponseEntity<String> again = refund(p, k, 3_000);
    assertThat(again.getBody()).isEqualTo(first.getBody());
    assertThat(again.getStatusCode()).isEqualTo(first.getStatusCode());
    assertThat(again.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
    assertThat(refunds(p)).isEqualTo(1);
    assertThat(reserved(p)).isEqualTo(3_000);
  }

  @Test
  void aKeyUsedForSomethingElseIsRefused() throws Exception {
    String p = captured();
    String other = captured();
    String k = key();
    refund(p, k, 3_000);
    assertThat(code(refund(p, k, 4_000))).isEqualTo("idempotency_key_reused");
    assertThat(code(refund(other, k, 3_000))).isEqualTo("idempotency_key_reused"); // same body!
    assertThat(code(post(k, body(ref())))).isEqualTo("idempotency_key_reused");
    assertThat(refunds(p) + refunds(other)).isEqualTo(1);
  }

  @Test
  void refundsCanNeverAddUpToMoreThanTheCapture() throws Exception {
    String p = captured();
    assertThat(refund(p, key(), 6_000).getStatusCode().value()).isEqualTo(202);
    String k = key();
    ResponseEntity<String> tooMuch = refund(p, k, 4_001);
    assertThat(tooMuch.getStatusCode().value()).isEqualTo(422);
    assertThat(code(tooMuch)).isEqualTo("refund_exceeds_captured");
    assertThat(json(tooMuch).at("/error/details/refundable_minor").asLong()).isEqualTo(4_000);
    // a refused request does not use up its key
    assertThat(refund(p, k, 4_000).getStatusCode().value()).isEqualTo(202);
    assertThat(reserved(p)).isEqualTo(10_000);
  }

  @Test
  void simultaneousRefundsCannotTogetherExceedTheCapture() throws Exception {
    String p = captured();
    List<Integer> statuses = atOnce(8, i -> refund(p, key(), 3_000));
    assertThat(statuses).filteredOn(s -> s == 202).hasSize(3); // 3 x 3,000 fit into 10,000
    assertThat(statuses).filteredOn(s -> s == 422).hasSize(5);
    assertThat(reserved(p)).isEqualTo(9_000);
  }

  @Test
  void simultaneousRetriesOfOneRefundCreateOneRefund() throws Exception {
    String p = captured();
    String k = key();
    assertThat(atOnce(8, i -> refund(p, k, 1_000))).containsOnly(202);
    assertThat(refunds(p)).isEqualTo(1);
    assertThat(reserved(p)).isEqualTo(1_000);
  }

  @Test
  void onlyACapturedPaymentCanBeRefunded() throws Exception {
    gateway.behaviour = c -> new GatewayResult.Declined("insufficient_funds");
    String failed = json(post(key(), body(ref()))).get("id").asText();
    ResponseEntity<String> r = refund(failed, key(), 100);
    assertThat(r.getStatusCode().value()).isEqualTo(409);
    assertThat(code(r)).isEqualTo("payment_not_refundable");
  }

  @Test
  void validationAndOwnership() throws Exception {
    String p = captured();
    assertThat(code(refund(KEY, p, null, amount(1)))).isEqualTo("missing_idempotency_key");
    for (String bad :
        List.of(
            "{}",
            amount(0),
            amount(-5),
            "{\"amount_minor\":\"5\"}",
            "{\"amount_minor\":5,\"x\":1}",
            "[]")) {
      assertThat(refund(KEY, p, key(), bad).getStatusCode().value()).as(bad).isEqualTo(400);
    }
    assertThat(refund(UUID.randomUUID().toString(), key(), 1).getStatusCode().value())
        .isEqualTo(404);
    assertThat(refund("not-a-uuid", key(), 1).getStatusCode().value()).isEqualTo(404);
    UUID other = UUID.randomUUID();
    JDBC.update(
        "insert into merchants (id, name, api_key_hash, webhook_signing_secret) values (?,?,encode(sha256(convert_to(?,'UTF8')),'hex'),'s')",
        other,
        "other",
        "other-" + other);
    assertThat(refund("Bearer other-" + other, p, key(), amount(1)).getStatusCode().value())
        .isEqualTo(404);
    assertThat(refunds(p)).isZero();
  }

  interface Call {
    ResponseEntity<String> at(int i);
  }

  static List<Integer> atOnce(int n, Call call) throws Exception {
    CountDownLatch go = new CountDownLatch(1);
    List<Future<Integer>> fs = new ArrayList<>();
    try (ExecutorService pool = Executors.newFixedThreadPool(n)) {
      for (int i = 0; i < n; i++) {
        int no = i;
        fs.add(
            pool.submit(() -> {
              go.await();
              return call.at(no).getStatusCode().value();
            }));
      }
      go.countDown();
      List<Integer> out = new ArrayList<>();
      for (Future<Integer> f : fs) out.add(f.get());
      return out;
    }
  }
}
