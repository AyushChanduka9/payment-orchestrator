package dev.payorch.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.payorch.core.UuidV7Generator;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** The database itself must refuse illegal states, even if application code has a bug. */
@Testcontainers
class MigrationConstraintsIT {

  @Container
  static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

  static JdbcTemplate jdbc;
  static final UUID MERCHANT = UUID.fromString("00000000-0000-7000-8000-000000000001");

  @BeforeAll
  static void migrate() {
    Flyway.configure()
        .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
        .locations("filesystem:../../db/migrations", "filesystem:../../db/seed")
        .load()
        .migrate();
    jdbc =
        new JdbcTemplate(
            new DriverManagerDataSource(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()));
  }

  private static UUID payment(String state, long amount, String currency, String method) {
    UUID id = UuidV7Generator.generate();
    Timestamp now = Timestamp.from(Instant.now());
    jdbc.update(
        "INSERT INTO payments (id, merchant_id, amount_minor, currency, method, instrument,"
            + " customer_ref, state, created_at, updated_at) VALUES (?,?,?,?,?,?,?,?,?,?)",
        id,
        MERCHANT,
        amount,
        currency,
        method,
        "411111",
        "ref-" + id,
        state,
        now,
        now);
    return id;
  }

  private static UUID attempt(UUID paymentId, int no, String state) {
    UUID id = UuidV7Generator.generate();
    Timestamp now = Timestamp.from(Instant.now());
    jdbc.update(
        "INSERT INTO payment_attempts (id, payment_id, gateway, attempt_no, state, created_at,"
            + " updated_at) VALUES (?,?,?,?,?,?,?)",
        id,
        paymentId,
        "alpha",
        no,
        state,
        now,
        now);
    return id;
  }

  @Test
  void devSeedMerchantExists() {
    assertThat(jdbc.queryForObject("select count(*) from merchants", Integer.class)).isEqualTo(1);
  }

  @Test
  void rejectsBadPayments() {
    assertThatThrownBy(() -> payment("created", 0, "INR", "card"))
        .isInstanceOf(DataIntegrityViolationException.class);
    assertThatThrownBy(() -> payment("created", -5, "INR", "card"))
        .isInstanceOf(DataIntegrityViolationException.class);
    assertThatThrownBy(() -> payment("bogus", 100, "INR", "card"))
        .isInstanceOf(DataIntegrityViolationException.class);
    assertThatThrownBy(() -> payment("created", 100, "inr", "card"))
        .isInstanceOf(DataIntegrityViolationException.class);
    assertThatThrownBy(() -> payment("created", 100, "INR", "cheque"))
        .isInstanceOf(DataIntegrityViolationException.class);
  }

  @Test
  void capturedPaymentMustNameItsAttempt() {
    assertThatThrownBy(() -> payment("captured", 100, "INR", "card"))
        .isInstanceOf(DataIntegrityViolationException.class);
  }

  @Test
  void onlyOneActiveAttemptPerPayment() {
    UUID p = payment("attempt_pending", 100, "INR", "card");
    attempt(p, 1, "pending");
    assertThatThrownBy(() -> attempt(p, 2, "pending"))
        .isInstanceOf(DataIntegrityViolationException.class);
    assertThatThrownBy(() -> attempt(p, 2, "unknown"))
        .isInstanceOf(DataIntegrityViolationException.class);
  }

  @Test
  void aSecondAttemptIsAllowedOnceTheFirstIsSettled() {
    UUID p = payment("routing", 100, "INR", "card");
    attempt(p, 1, "failed");
    attempt(p, 2, "pending");
    assertThatThrownBy(() -> attempt(p, 2, "failed")) // same attempt number twice
        .isInstanceOf(DataIntegrityViolationException.class);
  }

  @Test
  void atMostThreeAttemptsPerPayment() {
    UUID p = payment("routing", 100, "INR", "card");
    assertThatThrownBy(() -> attempt(p, 4, "failed"))
        .isInstanceOf(DataIntegrityViolationException.class);
  }

  @Test
  void idempotencyKeyIsUniquePerMerchantAndCompletedNeedsAResponse() {
    UUID p = payment("created", 100, "INR", "card");
    Timestamp now = Timestamp.from(Instant.now());
    String sql =
        "INSERT INTO idempotency_keys (merchant_id, idempotency_key, request_hash, status,"
            + " payment_id, response_status, created_at, expires_at) VALUES (?,?,?,?,?,?,?,?)";
    jdbc.update(sql, MERCHANT, "k1", "h", "in_progress", p, null, now, now);
    assertThatThrownBy(
            () -> jdbc.update(sql, MERCHANT, "k1", "h", "in_progress", p, null, now, now))
        .isInstanceOf(DataIntegrityViolationException.class);
    assertThatThrownBy(() -> jdbc.update(sql, MERCHANT, "k2", "h", "completed", p, null, now, now))
        .isInstanceOf(DataIntegrityViolationException.class);
    assertThatThrownBy(() -> jdbc.update(sql, MERCHANT, "k3", "h", "in_progress", p, 201, now, now))
        .isInstanceOf(DataIntegrityViolationException.class);
  }

  @Test
  void inboundWebhookEventsDedupeOnGatewayAndEventId() {
    String sql =
        "INSERT INTO inbound_webhook_events (gateway, event_id, event_type, raw_payload,"
            + " received_at) VALUES (?,?,?,?,now())";
    jdbc.update(sql, "alpha", "evt_1", "charge.succeeded", "{}");
    assertThatThrownBy(() -> jdbc.update(sql, "alpha", "evt_1", "charge.succeeded", "{}"))
        .isInstanceOf(DataIntegrityViolationException.class);
    jdbc.update(sql, "beta", "evt_1", "charge.succeeded", "{}"); // other gateway: fine
    assertThat(
            jdbc.update(
                sql + " ON CONFLICT (gateway, event_id) DO NOTHING",
                "alpha",
                "evt_1",
                "charge.succeeded",
                "{}"))
        .isZero();
  }

  // ---- V3: failure semantics ----

  private static final String REVERSAL_SQL =
      "INSERT INTO reversals (id, payment_id, attempt_id, gateway, amount_minor, reason, kind, state,"
          + " next_try_at, created_at, updated_at) VALUES (?,?,?,'alpha',?,?,?,?, now(), now(), now())";

  private static UUID succeededAttempt() {
    UUID p = payment("failed", 10_000, "INR", "card");
    return attempt(p, 1, "succeeded");
  }

  private static UUID paymentOf(UUID attempt) {
    return jdbc.queryForObject(
        "select payment_id from payment_attempts where id = ?", UUID.class, attempt);
  }

  @Test
  void aReversalIsUniquePerAttempt_soALateChargeCanOnlyBeScheduledForReversalOnce() {
    UUID a = succeededAttempt();
    jdbc.update(
        REVERSAL_SQL,
        UuidV7Generator.generate(),
        paymentOf(a),
        a,
        10_000,
        "late_success",
        "void",
        "pending");
    assertThatThrownBy(() ->
            jdbc.update(
                REVERSAL_SQL,
                UuidV7Generator.generate(),
                paymentOf(a),
                a,
                10_000,
                "double_charge",
                "void",
                "pending"))
        .isInstanceOf(DataIntegrityViolationException.class);
  }

  @Test
  void aReversalRejectsBadReasonKindStateAndAmount() {
    UUID a = succeededAttempt();
    UUID p = paymentOf(a);
    for (Object[] bad :
        new Object[][] {
          {10_000, "just_because", "void", "pending"},
          {10_000, "late_success", "chargeback", "pending"},
          {10_000, "late_success", "void", "done_ish"},
          {0, "late_success", "void", "pending"},
          {-5, "late_success", "void", "pending"}
        }) {
      assertThatThrownBy(() ->
              jdbc.update(
                  REVERSAL_SQL, UuidV7Generator.generate(), p, a, bad[0], bad[1], bad[2], bad[3]))
          .as(java.util.Arrays.toString(bad))
          .isInstanceOf(DataIntegrityViolationException.class);
    }
  }

  @Test
  void aReversalDefaultsToAPendingVoidDueNow() {
    UUID a = succeededAttempt();
    jdbc.update(
        "INSERT INTO reversals (id, payment_id, attempt_id, gateway, amount_minor, reason,"
            + " next_try_at, created_at, updated_at)"
            + " VALUES (?,?,?,'alpha',100,'late_success', now(), now(), now())",
        UuidV7Generator.generate(),
        paymentOf(a),
        a);
    var row = jdbc.queryForMap("select kind, state, tries from reversals where attempt_id = ?", a);
    assertThat(row.get("kind")).isEqualTo("void");
    assertThat(row.get("state")).isEqualTo("pending");
    assertThat(((Number) row.get("tries")).intValue()).isZero();
  }

  @Test
  void aReversalNeedsARealPaymentAndAttempt() {
    assertThatThrownBy(() ->
            jdbc.update(
                REVERSAL_SQL,
                UuidV7Generator.generate(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                100,
                "late_success",
                "void",
                "pending"))
        .isInstanceOf(DataIntegrityViolationException.class);
  }

  @Test
  void resolutionTrackingColumnsExistAndAreNullableUntilNeeded() {
    UUID p = payment("created", 100, "INR", "card");
    UUID a = attempt(p, 1, "pending");
    assertThat(
            jdbc.queryForObject(
                "select resolve_deadline from payments where id = ?", Timestamp.class, p))
        .isNull();
    var row =
        jdbc.queryForMap("select next_check_at, check_count from payment_attempts where id = ?", a);
    assertThat(row.get("next_check_at")).isNull();
    assertThat(((Number) row.get("check_count")).intValue()).isZero();
  }

  // ---- V4: routing ----

  private static final String DECISION_SQL =
      "INSERT INTO routing_decisions (attempt_id, strategy, gateway, reason, exploration,"
          + " stats_available, candidates, created_at)"
          + " VALUES (?, ?, 'alpha', 'why', false, true, ?::jsonb, now())";

  @Test
  void everyAttemptHasAtMostOneWellFormedDecision() {
    UUID a = succeededAttempt();
    assertThatThrownBy(() -> jdbc.update(DECISION_SQL, a, "coin_flip", "[]"))
        .isInstanceOf(DataIntegrityViolationException.class);
    assertThatThrownBy(() -> jdbc.update(DECISION_SQL, a, "static", "{}"))
        .isInstanceOf(DataIntegrityViolationException.class);
    assertThatThrownBy(() -> jdbc.update(DECISION_SQL, UUID.randomUUID(), "static", "[]"))
        .isInstanceOf(DataIntegrityViolationException.class);
    jdbc.update(DECISION_SQL, a, "static", "[]");
    assertThatThrownBy(() -> jdbc.update(DECISION_SQL, a, "static", "[]"))
        .isInstanceOf(DataIntegrityViolationException.class);
  }

  @Test
  void gatewayConfigsCoverEveryMethodAndRejectAmbiguousPriorityOrNegativeFees() {
    assertThat(jdbc.queryForObject("select count(*) from gateway_configs", Integer.class))
        .isEqualTo(9);
    assertThatThrownBy(() ->
            jdbc.update(
                "update gateway_configs set priority = 1 where gateway = 'beta' and method = 'card'"))
        .isInstanceOf(DataIntegrityViolationException.class);
    assertThatThrownBy(() -> jdbc.update("update gateway_configs set fee_fixed_minor = -1"))
        .isInstanceOf(DataIntegrityViolationException.class);
  }
}
