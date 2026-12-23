package dev.payorch.api;

import static dev.payorch.engine.testing.PostgresTestBase.JDBC;
import static dev.payorch.engine.testing.PostgresTestBase.POSTGRES;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.payorch.core.GatewayResult;
import dev.payorch.engine.testing.BrokenOnPurpose;
import dev.payorch.engine.testing.Gateways;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** What operators and the dashboard use: live routing stats, switches, search, exceptions. */
@Testcontainers
@Import(RoutingApiIT.Fakes.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AdminApiIT {
  static final ObjectMapper JSON = new ObjectMapper();

  @Container
  static GenericContainer<?> redis =
      new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

  @DynamicPropertySource
  static void props(DynamicPropertyRegistry r) {
    r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
    r.add("spring.datasource.username", POSTGRES::getUsername);
    r.add("spring.datasource.password", POSTGRES::getPassword);
    r.add("spring.flyway.enabled", () -> "false");
    r.add("spring.data.redis.host", redis::getHost);
    r.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
    r.add("payorch.routing.exploration-share", () -> "0");
    r.add("payorch.routing.redis-timeout", () -> "1s");
    r.add("payorch.routing.config-max-age", () -> "50ms");
  }

  @Autowired TestRestTemplate http;
  @Autowired Gateways gateways;
  @Autowired StringRedisTemplate redisTemplate;

  /** Routing uses a slightly old copy of the settings and reloads behind it: make it current. */
  @BeforeEach
  void freshSettings() throws Exception {
    restore();
    pay();
    Thread.sleep(150);
    pay();
    Thread.sleep(150);
    restore();
  }

  @AfterEach
  void restore() {
    gateways.reset();
    redisTemplate.getConnectionFactory().getConnection().serverCommands().flushAll();
    JDBC.update("update gateway_configs set enabled = true");
    JDBC.update("update gateway_configs set fee_bps = 200 where gateway='alpha' and method='card'");
    if (JDBC.queryForObject("select to_regclass('routing_settings') is not null", Boolean.class)) {
      JDBC.update("delete from routing_settings");
    }
  }

  ResponseEntity<String> call(HttpMethod m, String path, String body, String... headers) {
    HttpHeaders h = new HttpHeaders();
    h.setContentType(MediaType.APPLICATION_JSON);
    for (int i = 0; i < headers.length; i += 2) h.set(headers[i], headers[i + 1]);
    return http.exchange(path, m, new HttpEntity<>(body, h), String.class);
  }

  ResponseEntity<String> admin(HttpMethod m, String path, String body) {
    return call(m, path, body, "X-Admin-Key", "admin_key_dev");
  }

  JsonNode get(String path) throws Exception {
    ResponseEntity<String> r = admin(HttpMethod.GET, path, null);
    assertThat(r.getStatusCode().value()).as(path + " " + r.getBody()).isEqualTo(200);
    return JSON.readTree(r.getBody());
  }

  void put(String path, String body, int status) {
    ResponseEntity<String> r = admin(HttpMethod.PUT, path, body);
    assertThat(r.getStatusCode().value()).as(r.getBody()).isEqualTo(status);
  }

  JsonNode pay() throws Exception {
    return pay("r-" + UUID.randomUUID());
  }

  JsonNode pay(String customerRef) throws Exception {
    return JSON.readTree(
        call(
                HttpMethod.POST,
                "/v1/payments",
                "{\"amount_minor\":10000,\"currency\":\"INR\",\"method\":\"card\","
                    + "\"instrument\":\"411111\",\"customer_ref\":\""
                    + customerRef
                    + "\"}",
                "Authorization",
                "Bearer test_key_dev_merchant_1",
                "Idempotency-Key",
                UUID.randomUUID().toString())
            .getBody());
  }

  JsonNode firstDecision(JsonNode payment) throws Exception {
    return get("/internal/payments/" + payment.get("id").asText()).get("decisions").get(0);
  }

  static JsonNode gateway(JsonNode stats, String gateway, String method) {
    for (JsonNode g : stats.get("gateways")) {
      if (g.get("gateway").asText().equals(gateway) && g.get("method").asText().equals(method)) {
        return g;
      }
    }
    throw new AssertionError("no " + gateway + " " + method + " in " + stats);
  }

  @Test
  void everyAdminRouteNeedsTheAdminKey_andAMerchantKeyIsNotOne() {
    String[][] routes = {
      {"GET", "/v1/routing/stats"},
      {"PUT", "/v1/routing/strategy"},
      {"PUT", "/v1/gateways/alpha"},
      {"GET", "/internal/payments"},
      {"GET", "/internal/payments/" + UUID.randomUUID()},
      {"GET", "/internal/exceptions"},
      {"GET", "/v1/routing/../routing/stats"}
    };
    for (String[] r : routes) {
      HttpMethod m = HttpMethod.valueOf(r[0]);
      assertThat(call(m, r[1], "{}").getStatusCode().value()).as(r[1]).isEqualTo(401);
      assertThat(
              call(m, r[1], "{}", "Authorization", "Bearer test_key_dev_merchant_1")
                  .getStatusCode()
                  .value())
          .as(r[1])
          .isEqualTo(401);
      assertThat(call(m, r[1], "{}", "X-Admin-Key", "wrong").getStatusCode().value())
          .as(r[1])
          .isEqualTo(401);
    }
    // Gateways have no admin key: their webhooks are judged by signature, as before.
    ResponseEntity<String> hook = call(HttpMethod.POST, "/v1/gateways/alpha/webhooks", "{}");
    assertThat(hook.getBody()).contains("invalid_signature");
  }

  @Test
  void theStrategyCanBeSwitchedWhileRunning() throws Exception {
    assertThat(get("/v1/routing/stats").get("strategy").asText()).isEqualTo("success_rate");
    pay();
    put("/v1/routing/strategy", "{\"strategy\":\"cost_aware\"}", 200);
    Thread.sleep(100);
    pay(); // the first decision after the copy went stale still uses it, and triggers the reload
    Thread.sleep(200);
    assertThat(firstDecision(pay()).get("strategy").asText()).isEqualTo("cost_aware");
    assertThat(get("/v1/routing/stats").get("strategy").asText()).isEqualTo("cost_aware");

    put("/v1/routing/strategy", "{\"strategy\":\"coin_toss\"}", 400);
    put("/v1/routing/strategy", "{}", 400);
    assertThat(get("/v1/routing/stats").get("strategy").asText()).isEqualTo("cost_aware");
  }

  @Test
  void aGatewayCanBeTakenOutAndItsFeeChanged() throws Exception {
    pay();
    assertThat(gateways.alpha.calls).hasSize(1);
    put("/v1/gateways/alpha", "{\"enabled\":false}", 200);
    put("/v1/gateways/alpha", "{\"method\":\"card\",\"fee_bps\":500}", 200);
    Thread.sleep(100);
    pay();
    Thread.sleep(200);
    gateways.reset();
    JsonNode d = firstDecision(pay());
    assertThat(gateways.alpha.calls).isEmpty();
    assertThat(d.get("gateway").asText()).isEqualTo("beta");
    assertThat(d.get("candidates").get(0).get("excluded").asText()).isEqualTo("disabled");
    assertThat(d.get("candidates").get(0).get("fee_minor").asLong()).isEqualTo(700);
    JsonNode stats = get("/v1/routing/stats");
    assertThat(gateway(stats, "alpha", "upi").get("enabled").asBoolean()).isFalse();
    assertThat(gateway(stats, "beta", "card").get("enabled").asBoolean()).isTrue();
  }

  @Test
  void nonsenseGatewaySettingsAreRefused() {
    put("/v1/gateways/delta", "{\"enabled\":false}", 404);
    put("/v1/gateways/alpha", "{}", 400);
    put("/v1/gateways/alpha", "{\"enable\":false}", 400); // a typo must not look like success
    put("/v1/gateways/alpha", "{\"fee_bps\":10}", 400); // fees differ per method: say which
    put("/v1/gateways/alpha", "{\"method\":\"card\",\"fee_bps\":-1}", 400);
    put("/v1/gateways/alpha", "{\"method\":\"cheque\",\"enabled\":true}", 400);
  }

  @RepeatedTest(5)
  void theLastEnabledGatewayCannotBeSwitchedOff_evenByTwoOperatorsAtOnce() throws Exception {
    put("/v1/gateways/gamma", "{\"enabled\":false}", 200);
    CountDownLatch go = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(2)) {
      for (String g : new String[] {"alpha", "beta"}) {
        pool.submit(() -> {
          go.await();
          return admin(HttpMethod.PUT, "/v1/gateways/" + g, "{\"enabled\":false}");
        });
      }
      go.countDown();
    }
    assertThat(
            JDBC.queryForList(
                "select count(*) from gateway_configs where enabled group by method", Long.class))
        .containsExactly(1L, 1L, 1L);
  }

  @Test
  void statsShowWhatRoutingKnows() throws Exception {
    gateways.alpha.behaviour =
        c -> new GatewayResult.Failed(GatewayResult.Failed.Kind.CONFIG, "bad_credentials");
    pay();
    JsonNode stats = get("/v1/routing/stats");
    assertThat(stats.get("gateways")).hasSize(9);
    JsonNode alpha = gateway(stats, "alpha", "card");
    assertThat(alpha.get("breaker").asText()).isEqualTo("open");
    assertThat(alpha.get("faults").asLong()).isEqualTo(1);
    assertThat(alpha.get("success_rate").asDouble()).isZero();
    JsonNode beta = gateway(stats, "beta", "card");
    assertThat(beta.get("breaker").asText()).isEqualTo("closed");
    assertThat(beta.get("successes").asLong()).isEqualTo(1);
    assertThat(beta.get("banks").get(0).get("bank").asText()).isEqualTo("nimbus");
    assertThat(beta.get("fee_bps").asInt()).isEqualTo(190);
    assertThat(gateway(stats, "gamma", "upi").get("success_rate").isNull()).isTrue(); // unknown
  }

  @Test
  void paymentsAreFoundByAnyIdAPersonMightHave() throws Exception {
    String ref = "find-" + UUID.randomUUID();
    JsonNode p = pay(ref);
    String id = p.get("id").asText();
    String attempt = p.get("attempts").get(0).get("id").asText();
    for (String q : new String[] {id, attempt, ref}) {
      JsonNode found = get("/internal/payments?query=" + q).get("payments");
      assertThat(found).as(q).hasSize(1);
      assertThat(found.get(0).get("id").asText()).isEqualTo(id);
      assertThat(found.get(0).get("gateway").asText()).isEqualTo("alpha");
    }
    assertThat(get("/internal/payments?query=nothing-like-this").get("payments")).isEmpty();
    pay();
    JsonNode latest = get("/internal/payments?state=captured&limit=2").get("payments");
    assertThat(latest).hasSize(2);
    assertThat(latest.get(0).get("id").asText()).isGreaterThan(latest.get(1).get("id").asText());
    assertThat(admin(HttpMethod.GET, "/internal/payments?state=lost", null).getStatusCode().value())
        .isEqualTo(400);
    assertThat(
            admin(HttpMethod.GET, "/internal/payments?limit=100000", null).getStatusCode().value())
        .isEqualTo(400);
  }

  @Test
  void onePaymentShowsItsWholeStory() throws Exception {
    JsonNode p = pay();
    String attempt = p.get("attempts").get(0).get("id").asText();
    String event =
        "{\"event_id\":\"evt-"
            + UUID.randomUUID()
            + "\",\"type\":\"charge.succeeded\",\"data\":{\"id\":\""
            + attempt
            + "\",\"amount_minor\":10000,\"currency\":\"INR\"}}";
    Mac mac = Mac.getInstance("HmacSHA256");
    mac.init(new SecretKeySpec("whsec_alpha_dev".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
    String signature =
        "sha256=" + HexFormat.of().formatHex(mac.doFinal(event.getBytes(StandardCharsets.UTF_8)));
    ResponseEntity<String> hook =
        call(HttpMethod.POST, "/v1/gateways/alpha/webhooks", event, "X-Signature", signature);
    assertThat(hook.getStatusCode().value()).as(hook.getBody()).isEqualTo(200);

    JsonNode d = get("/internal/payments/" + p.get("id").asText());
    assertThat(d.get("payment").get("state").asText()).isEqualTo("captured");
    assertThat(d.get("payment").get("attempts")).hasSize(1);
    assertThat(d.get("decisions")).hasSize(1);
    assertThat(d.get("decisions").get(0).get("attempt_was_unknown").asBoolean()).isFalse();
    assertThat(d.get("webhooks")).hasSize(1);
    assertThat(d.get("webhooks").get(0).get("event_type").asText()).isEqualTo("charge.succeeded");
    assertThat(d.get("webhooks").get(0).get("result").asText()).isEqualTo("duplicate");
    assertThat(d.get("ledger")).hasSize(6); // capture: 2 lines, fee: 4
    assertThat(d.get("ledger").get(0).get("event").asText()).isEqualTo("capture");
    assertThat(d.get("reversals")).isEmpty();
    assertThat(d.has("trace_id")).isTrue();
    assertThat(
            admin(HttpMethod.GET, "/internal/payments/" + UUID.randomUUID(), null)
                .getStatusCode()
                .value())
        .isEqualTo(404);
  }

  @Test
  @BrokenOnPurpose("one row of each kind, inserted by hand")
  void whatNeedsAPersonIsListed() throws Exception {
    String id = pay().get("id").asText();
    String attempt =
        JDBC.queryForObject(
            "select id::text from payment_attempts where payment_id = ?::uuid", String.class, id);
    JDBC.update("update payments set state = 'needs_review' where id = ?::uuid", id);
    JDBC.update(
        "insert into reversals (id,payment_id,attempt_id,gateway,reason,amount_minor,state,next_try_at,created_at,updated_at)"
            + " values (gen_random_uuid(),?::uuid,?::uuid,'alpha','double_charge',10000,'done',now(),now(),now())",
        id,
        attempt);
    String subject = "charge:" + UUID.randomUUID();
    JDBC.update(
        "insert into recon_exceptions (id,gateway,settlement_date,exception_type,subject,details)"
            + " values (gen_random_uuid(),'alpha',current_date,'missing_in_engine',?,'{\"amount_minor\":5}')",
        subject);
    JDBC.update(
        "insert into recon_exceptions (id,gateway,settlement_date,exception_type,subject,details,resolved_at)"
            + " values (gen_random_uuid(),'alpha',current_date,'missing_in_engine',?,'{}',now())",
        subject + "-closed");
    JsonNode e = get("/internal/exceptions");
    assertThat(e.get("needs_review").findValuesAsText("payment_id")).contains(id);
    assertThat(e.get("unexpected_charges").findValuesAsText("attempt_id")).contains(attempt);
    assertThat(e.get("reconciliation").findValuesAsText("subject"))
        .contains(subject)
        .doesNotContain(subject + "-closed");
    JDBC.update("update payments set state = 'captured' where id = ?::uuid", id);
  }

  @Test
  void showsHowFarEachGatewaysNoCanBeTrusted_andWhatOnePaymentWaitedFor() throws Exception {
    String id = pay().get("id").asText();
    String attempt =
        JDBC.queryForObject(
            "select id::text from payment_attempts where payment_id = ?::uuid", String.class, id);
    JDBC.update(
        "insert into gateway_refusals (attempt_id,gateway,kind,said_no_at,wait_seconds,wait_reason,"
            + "seen_refusals,seen_missed,risk_bound,risk_limit,charged_at,charged_question)"
            + " select id,gateway,'refused',now(),30,'too_little_evidence',0,0,1,0.005,now(),5"
            + " from payment_attempts where id = ?::uuid",
        attempt);
    JsonNode trust = get("/v1/routing/refusals");
    assertThat(trust.get("mode").asText()).isEqualTo("off");
    JsonNode g = trust.get("gateways").get(0);
    assertThat(g.get("taken_back").asInt()).isEqualTo(1);
    assertThat(g.get("learned_wait_seconds").asInt()).isEqualTo(30);

    JsonNode refusal = get("/internal/payments/" + id).get("decisions").get(0).get("refusal");
    assertThat(refusal.get("wait_seconds").asInt()).isEqualTo(30);
    assertThat(refusal.get("taken_back").asBoolean()).isTrue();
    JDBC.update("delete from gateway_refusals");
  }
}
