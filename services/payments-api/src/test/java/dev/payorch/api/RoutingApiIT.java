package dev.payorch.api;

import static dev.payorch.engine.testing.PostgresTestBase.JDBC;
import static dev.payorch.engine.testing.PostgresTestBase.POSTGRES;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.payorch.core.GatewayResult;
import dev.payorch.core.PaymentMethod;
import dev.payorch.engine.GatewayClients;
import dev.payorch.engine.JdbcGatewayCatalog;
import dev.payorch.engine.testing.Gateways;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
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

/** Adaptive routing through the real API, Postgres and Redis: it learns, and it can explain. */
@Testcontainers
@AutoConfigureObservability
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class RoutingApiIT {
  static final String KEY = "Bearer test_key_dev_merchant_1";
  static final ObjectMapper JSON = new ObjectMapper();

  @Container
  static GenericContainer<?> redis =
      new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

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
    r.add("spring.flyway.enabled", () -> "false");
    r.add("spring.data.redis.host", redis::getHost);
    r.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
    r.add("payorch.routing.exploration-share", () -> "0"); // deterministic
    r.add("payorch.routing.redis-timeout", () -> "1s"); // a slow test machine is not an outage
  }

  @Autowired TestRestTemplate http;
  @Autowired Gateways gateways;
  @Autowired StringRedisTemplate redisTemplate;

  @BeforeEach
  void reset() {
    gateways.reset();
    redisTemplate.getConnectionFactory().getConnection().serverCommands().flushAll();
  }

  JsonNode pay() throws Exception {
    HttpHeaders h = new HttpHeaders();
    h.setContentType(MediaType.APPLICATION_JSON);
    h.set("Authorization", KEY);
    h.set("Idempotency-Key", "k-" + UUID.randomUUID());
    String body =
        "{\"amount_minor\":10000,\"currency\":\"INR\",\"method\":\"card\",\"instrument\":\"411111\","
            + "\"customer_ref\":\"r-"
            + UUID.randomUUID()
            + "\"}";
    return JSON.readTree(
        http.exchange("/v1/payments", HttpMethod.POST, new HttpEntity<>(body, h), String.class)
            .getBody());
  }

  ResponseEntity<String> decision(String key, String paymentId) {
    HttpHeaders h = new HttpHeaders();
    h.set("Authorization", key);
    return http.exchange(
        "/v1/payments/" + paymentId + "/decision",
        HttpMethod.GET,
        new HttpEntity<>(h),
        String.class);
  }

  @Test
  void trafficLearnsToAvoidAFailingGateway_andEachAttemptIsExplained() throws Exception {
    gateways.alpha.behaviour =
        c -> new GatewayResult.Failed(GatewayResult.Failed.Kind.SOFT, "rate_limited");
    JsonNode first = pay();
    assertThat(first.get("state").asText()).isEqualTo("captured");
    for (int i = 0; i < 5; i++) pay();
    int alphaCalls = gateways.alpha.calls.size();
    for (int i = 0; i < 10; i++) pay();
    assertThat(gateways.alpha.calls).as("no more traffic to alpha").hasSize(alphaCalls);
    assertThat(alphaCalls).isLessThan(6);

    JsonNode d = JSON.readTree(decision(KEY, first.get("id").asText()).getBody());
    assertThat(d.get("payment_id")).isEqualTo(first.get("id"));
    JsonNode ds = d.get("decisions");
    assertThat(ds).hasSize(2); // the failed attempt and the failover
    assertThat(ds.get(0).get("gateway").asText()).isEqualTo("alpha");
    assertThat(ds.get(0).get("attempt_state").asText()).isEqualTo("failed");
    assertThat(ds.get(1).get("gateway").asText()).isEqualTo("beta");
    assertThat(ds.get(1).get("strategy").asText()).isEqualTo("success_rate");
    assertThat(ds.get(1).get("reason").asText()).isNotBlank();
    assertThat(ds.get(1).get("stats_available").asBoolean()).isTrue();
    JsonNode candidates = ds.get(1).get("candidates");
    assertThat(candidates).hasSize(3);
    assertThat(candidates.get(0).get("excluded").asText()).isEqualTo("already_tried");
    assertThat(candidates.get(1).get("success_rate").asDouble()).isBetween(0.9, 1.0);
    assertThat(candidates.get(1).get("fee_minor").asLong()).isEqualTo(390);
  }

  @Test
  void hardDeclinesDoNotCountAgainstTheGateway() throws Exception {
    gateways.alpha.behaviour = c -> new GatewayResult.Declined("insufficient_funds");
    for (int i = 0; i < 15; i++) pay();
    assertThat(gateways.alpha.calls).hasSize(15);
    assertThat(gateways.beta.calls).isEmpty();
  }

  @Test
  void aTimeoutCountsAgainstTheGateway() throws Exception {
    gateways.alpha.behaviour = c -> new GatewayResult.Unknown("timeout");
    for (int i = 0; i < 8; i++) pay();
    assertThat(gateways.alpha.calls.size()).isLessThan(6);
    assertThat(gateways.beta.calls).isNotEmpty();
  }

  @Test
  void decisionsArePrivateToTheMerchant() throws Exception {
    String id = pay().get("id").asText();
    String other = "other_" + UUID.randomUUID();
    String hash =
        HexFormat.of()
            .formatHex(
                MessageDigest.getInstance("SHA-256")
                    .digest(other.getBytes(StandardCharsets.UTF_8)));
    JDBC.update(
        "insert into merchants (id, name, api_key_hash, webhook_signing_secret) values (?, 'other', ?, 's')",
        UUID.randomUUID(),
        hash);
    assertThat(decision("Bearer " + other, id).getStatusCode().value()).isEqualTo(404);
    assertThat(decision("Bearer nope", id).getStatusCode().value()).isEqualTo(401);
    assertThat(decision(KEY, "not-a-uuid").getStatusCode().value()).isEqualTo(404);
    assertThat(decision(KEY, id).getStatusCode().value()).isEqualTo(200);
  }

  @Test
  void routingIsMeasured() throws Exception {
    pay();
    String metrics = http.getForObject("/actuator/prometheus", String.class);
    assertThat(metrics)
        .contains("routing_latency_seconds_bucket")
        .contains("routing_decisions_total");
  }

  @Test
  void gatewayConfigIsCached_thenReloadedInTheBackground() throws Exception {
    AtomicLong clock = new AtomicLong(1_000);
    JdbcGatewayCatalog catalog = new JdbcGatewayCatalog(JDBC, 5_000, clock::get);
    assertThat(catalog.options(PaymentMethod.CARD, "INR")).hasSize(3).allMatch(o -> o.enabled());
    assertThat(catalog.options(PaymentMethod.CARD, "USD")).isEmpty();
    JDBC.update("update gateway_configs set enabled = false where gateway = 'gamma'");
    try {
      assertThat(catalog.options(PaymentMethod.CARD, "INR").get(2).enabled()).isTrue(); // cached
      clock.addAndGet(5_001);
      long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
      while (catalog.options(PaymentMethod.CARD, "INR").get(2).enabled()) {
        assertThat(System.nanoTime()).as("reload took too long").isLessThan(deadline);
        Thread.sleep(20);
      }
    } finally {
      JDBC.update("update gateway_configs set enabled = true where gateway = 'gamma'");
    }
  }

  @Test
  void prometheusShowsEveryBusinessMetricOfTheSpec() throws Exception {
    gateways.alpha.behaviour =
        c -> new GatewayResult.Failed(GatewayResult.Failed.Kind.CONFIG, "bad_credentials");
    pay(); // a config error trips alpha's breaker and fails over
    Thread.sleep(1_100); // the breaker gauge reads Redis at most once a second
    String text = http.getForObject("/actuator/prometheus", String.class);
    assertThat(text)
        .contains("payments_total{", "attempts_total{", "failovers_total{")
        .contains("attempt_latency_seconds_bucket{", "routing_latency_seconds_bucket{")
        .contains("routing_decisions_total{", "payment_fees_minor_total{")
        .contains("payment_captures_total{");
    assertThat(sample(text, "breaker_state{", "gateway=\"alpha\"", "method=\"card\"")).isEqualTo(2);
    assertThat(sample(text, "breaker_state{", "gateway=\"beta\"", "method=\"card\"")).isEqualTo(0);
    // Exists from the start: a series that only appears with the first double charge starts at 1,
    // and Prometheus cannot see an increase in that.
    assertThat(sample(text, "double_charges_detected_total{", "gateway=\"beta\"")).isEqualTo(0);
  }

  static double sample(String text, String name, String... labels) {
    return text.lines()
        .filter(l -> l.startsWith(name) && java.util.Arrays.stream(labels).allMatch(l::contains))
        .mapToDouble(l -> Double.parseDouble(l.substring(l.lastIndexOf(' ') + 1)))
        .findFirst()
        .orElse(Double.NaN);
  }
}
