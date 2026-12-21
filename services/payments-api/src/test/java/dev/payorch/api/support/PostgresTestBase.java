package dev.payorch.api.support;

import dev.payorch.core.UuidV7Generator;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

/** One shared Postgres for all DB tests in a JVM (started once, migrated once). */
public final class PostgresTestBase {
  public static final UUID MERCHANT = UUID.fromString("00000000-0000-7000-8000-000000000001");
  public static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:16-alpine");
  public static final DataSource DATA_SOURCE;
  public static final JdbcTemplate JDBC;

  static {
    POSTGRES.start();
    Flyway.configure()
        .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
        .locations("filesystem:../../db/migrations", "filesystem:../../db/seed")
        .load()
        .migrate();
    DriverManagerDataSource ds =
        new DriverManagerDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    DATA_SOURCE = ds;
    JDBC = new JdbcTemplate(ds);
  }

  private PostgresTestBase() {}

  /**
   * A payment in the given state with one attempt in the given state. Returns {paymentId,
   * attemptId}.
   */
  public static UUID[] paymentWithAttempt(String paymentState, String attemptState) {
    UUID p = UuidV7Generator.generate();
    UUID a = UuidV7Generator.generate();
    Timestamp now = Timestamp.from(Instant.now());
    JDBC.update(
        "INSERT INTO payments (id, merchant_id, amount_minor, currency, method, instrument,"
            + " customer_ref, state, created_at, updated_at) VALUES (?,?,?,?,?,?,?,?,?,?)",
        p,
        MERCHANT,
        10_000,
        "INR",
        "card",
        "411111",
        "ref-" + p,
        paymentState,
        now,
        now);
    JDBC.update(
        "INSERT INTO payment_attempts (id, payment_id, gateway, attempt_no, state, created_at,"
            + " updated_at) VALUES (?,?,?,?,?,?,?)",
        a,
        p,
        "alpha",
        1,
        attemptState,
        now,
        now);
    return new UUID[] {p, a};
  }
}
