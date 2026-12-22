package dev.payorch.worker;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Boots the whole service against real Postgres and Redis and checks the Phase 1 exit conditions.
 */
@Testcontainers
@AutoConfigureObservability // Spring Boot turns metrics export off in tests unless asked
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PaymentsWorkerSmokeIT {

  @Container
  static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

  @Container
  static GenericContainer<?> redis =
      new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

  @DynamicPropertySource
  static void connections(DynamicPropertyRegistry registry) {
    // The container stops before the context does: do not wait 30 s for it at shutdown.
    registry.add("spring.datasource.hikari.connection-timeout", () -> "3000");
    registry.add("spring.flyway.enabled", () -> "false"); // migrated below, by the tables' owner
    registry.add("spring.datasource.url", postgres::getJdbcUrl);
    registry.add("spring.datasource.username", () -> "payorch_app"); // as in production
    registry.add("spring.datasource.password", () -> "payorch_app");
    registry.add("spring.data.redis.host", redis::getHost);
    registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
  }

  @BeforeAll
  static void migrate() {
    // Same SQL files the docker-compose "migrate" container runs.
    Flyway.configure()
        .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
        .locations("filesystem:../../db/migrations", "filesystem:../../db/seed")
        .load()
        .migrate();
  }

  @Autowired TestRestTemplate http;
  @Autowired StringRedisTemplate redisTemplate;

  @Test
  void healthIsUpWithDatabaseAndRedis() {
    String body = http.getForObject("/actuator/health", String.class);
    assertThat(body).contains("\"status\":\"UP\"").contains("\"db\"").contains("\"redis\"");
  }

  @Test
  void baselineMigrationWasApplied() {
    // The service's own user may not even read this table.
    JdbcTemplate owner =
        new JdbcTemplate(
            new org.springframework.jdbc.datasource.DriverManagerDataSource(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()));
    List<String> versions =
        owner.queryForList("select version from flyway_schema_history where success", String.class);
    assertThat(versions).contains("1");
  }

  @Test
  void redisAnswersPing() {
    assertThat(redisTemplate.getConnectionFactory().getConnection().ping()).isEqualTo("PONG");
  }

  @Test
  void prometheusMetricsCarryTheServiceTag() {
    String body = http.getForObject("/actuator/prometheus", String.class);
    assertThat(body).contains("service=\"payments-worker\"");
  }

  @Test
  void reconciliationOnDemandNeedsTheAdminKey() {
    String url = "/internal/recon/runs?gateway=alpha&date=2026-01-01";
    assertThat(http.postForEntity(url, null, String.class).getStatusCode().value()).isEqualTo(401);
    var headers = new org.springframework.http.HttpHeaders();
    headers.set("X-Admin-Key", "wrong");
    assertThat(
            http.postForEntity(
                    url, new org.springframework.http.HttpEntity<>(headers), String.class)
                .getStatusCode()
                .value())
        .isEqualTo(401);
    headers.set("X-Admin-Key", "admin_key_dev");
    assertThat(
            http.postForEntity(
                    url.replace("alpha", "nobody"),
                    new org.springframework.http.HttpEntity<>(headers),
                    String.class)
                .getStatusCode()
                .value())
        .isEqualTo(404);
  }

  @Test
  void invariantsOnDemandNeedTheAdminKey() {
    assertThat(http.getForEntity("/internal/invariants", String.class).getStatusCode().value())
        .isEqualTo(401);
    var headers = new org.springframework.http.HttpHeaders();
    headers.set("X-Admin-Key", "admin_key_dev");
    var answer =
        http.exchange(
            "/internal/invariants",
            org.springframework.http.HttpMethod.GET,
            new org.springframework.http.HttpEntity<>(headers),
            String.class);
    assertThat(answer.getStatusCode().value()).isEqualTo(200);
    assertThat(answer.getBody()).contains("\"count\":0");
    assertThat(http.getForObject("/actuator/prometheus", String.class))
        .containsPattern("invariant_violations\\{[^}]*} 0\\.0");
  }
}
