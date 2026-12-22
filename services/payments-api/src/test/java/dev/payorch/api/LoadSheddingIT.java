package dev.payorch.api;

import static dev.payorch.engine.testing.PostgresTestBase.JDBC;
import static dev.payorch.engine.testing.PostgresTestBase.POSTGRES;
import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import dev.payorch.engine.GatewayClients;
import dev.payorch.engine.testing.Gateways;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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

/**
 * When requests queue for the database, new work is refused at once and accepted work is finished.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class LoadSheddingIT {
  static final int POOL = 2;
  static final int LIMIT = 3;

  @TestConfiguration
  static class Fakes {
    @Bean
    @Primary
    GatewayClients fakeGatewayClients() {
      return new Gateways().clients();
    }
  }

  @DynamicPropertySource
  static void props(DynamicPropertyRegistry r) {
    r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
    r.add("spring.datasource.username", POSTGRES::getUsername);
    r.add("spring.datasource.password", POSTGRES::getPassword);
    r.add("spring.datasource.hikari.maximum-pool-size", () -> POOL);
    r.add("spring.data.redis.port", () -> "1");
    r.add("spring.flyway.enabled", () -> "false");
    r.add("payorch.overload.max-waiting-for-db", () -> LIMIT);
  }

  @Autowired TestRestTemplate http;
  @Autowired HikariDataSource pool;
  @Autowired MeterRegistry meters;

  ResponseEntity<String> pay(String key) {
    HttpHeaders h = new HttpHeaders();
    h.setContentType(MediaType.APPLICATION_JSON);
    h.set("Authorization", "Bearer test_key_dev_merchant_1");
    h.set("Idempotency-Key", key);
    String body =
        "{\"amount_minor\":100,\"currency\":\"INR\",\"method\":\"card\",\"instrument\":\"411111\",\"customer_ref\":\""
            + key
            + "\"}";
    return http.exchange("/v1/payments", HttpMethod.POST, new HttpEntity<>(body, h), String.class);
  }

  int waiting() {
    return pool.getHikariPoolMXBean().getThreadsAwaitingConnection();
  }

  @Test
  void newPaymentsAreRefusedAtOnce_andWaitingOnesStillSucceed() throws Exception {
    assertThat(pay("warm-" + UUID.randomUUID()).getStatusCode().value()).isEqualTo(201);
    ExecutorService clients = Executors.newVirtualThreadPerTaskExecutor();
    List<Connection> taken = new ArrayList<>();
    List<Future<ResponseEntity<String>>> accepted = new ArrayList<>();
    String refusedKey = "refused-" + UUID.randomUUID();
    try {
      for (int i = 0; i < POOL; i++) taken.add(pool.getConnection()); // the database is "stuck"
      for (int i = 0; i < LIMIT; i++) {
        int expected = i + 1;
        accepted.add(clients.submit(() -> pay("waits-" + UUID.randomUUID())));
        for (int t = 0; t < 200 && waiting() < expected; t++) Thread.sleep(10);
      }
      assertThat(waiting()).isEqualTo(LIMIT);

      long start = System.nanoTime();
      ResponseEntity<String> refused = pay(refusedKey);
      long ms = (System.nanoTime() - start) / 1_000_000;

      assertThat(refused.getStatusCode().value()).isEqualTo(503);
      assertThat(refused.getHeaders().getFirst("Retry-After")).isEqualTo("1");
      assertThat(refused.getBody()).contains("\"code\":\"overloaded\"");
      assertThat(ms).as("refused without waiting for the database").isLessThan(1_000);
      assertThat(meters.get("requests.shed").counter().count()).isEqualTo(1);
    } finally {
      for (Connection c : taken) c.close();
    }
    for (Future<ResponseEntity<String>> f : accepted) {
      assertThat(f.get().getStatusCode().value()).isEqualTo(201);
    }
    // Nothing was remembered about the refused request, so the retry is a normal first try.
    assertThat(
            JDBC.queryForObject(
                "select count(*) from payments where customer_ref = ?", Integer.class, refusedKey))
        .isZero();
    assertThat(pay(refusedKey).getStatusCode().value()).isEqualTo(201);
  }

  @Test
  void healthAndReadsAreNeverRefused() throws Exception {
    List<Connection> taken = new ArrayList<>();
    try (ExecutorService clients = Executors.newVirtualThreadPerTaskExecutor()) {
      List<Future<?>> waiters = new ArrayList<>();
      try {
        for (int i = 0; i < POOL; i++) taken.add(pool.getConnection());
        for (int i = 0; i < LIMIT; i++)
          waiters.add(clients.submit(() -> pay("w-" + UUID.randomUUID())));
        for (int t = 0; t < 200 && waiting() < LIMIT; t++) Thread.sleep(10);
        assertThat(
                http.getForEntity("/actuator/health/liveness", String.class)
                    .getStatusCode()
                    .value())
            .isEqualTo(200);
      } finally {
        for (Connection c : taken) c.close();
      }
      for (Future<?> w : waiters) w.get();
    }
  }
}
