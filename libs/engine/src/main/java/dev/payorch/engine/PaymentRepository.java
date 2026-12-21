package dev.payorch.engine;

import dev.payorch.core.PaymentEvent;
import dev.payorch.core.PaymentMethod;
import dev.payorch.core.PaymentState;
import dev.payorch.core.StateMachine;
import dev.payorch.core.UuidV7Generator;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;

/** Explicit SQL for payments and attempts. Every state change is a guarded UPDATE. */
public class PaymentRepository {
  public record PaymentRow(
      UUID id,
      UUID merchantId,
      long amountMinor,
      String currency,
      PaymentMethod method,
      String instrument,
      String customerRef,
      PaymentState state,
      int version) {}

  public record AttemptRow(UUID id, String gateway, int attemptNo, String state) {}

  private final JdbcTemplate jdbc;

  public PaymentRepository(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  /** A payment as the merchant asked for it. */
  public record NewPayment(
      long amountMinor,
      String currency,
      String method,
      String instrument,
      String customerRef,
      Map<String, String> metadata) {}

  public void insertPayment(UUID id, UUID merchantId, NewPayment r) {
    Timestamp now = Timestamp.from(Instant.now());
    jdbc.update(
        "INSERT INTO payments (id, merchant_id, amount_minor, currency, method, instrument,"
            + " customer_ref, metadata, state, created_at, updated_at)"
            + " VALUES (?,?,?,?,?,?,?,?::jsonb,'created',?,?)",
        id,
        merchantId,
        r.amountMinor(),
        r.currency(),
        r.method(),
        r.instrument(),
        r.customerRef(),
        metadataJson(r.metadata()),
        now,
        now);
  }

  private static String metadataJson(Map<String, String> m) {
    try {
      return new com.fasterxml.jackson.databind.ObjectMapper()
          .writeValueAsString(m == null ? Map.of() : m);
    } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
      throw new IllegalStateException(e);
    }
  }

  public Optional<PaymentRow> find(UUID id) {
    return jdbc
        .query(
            "SELECT id, merchant_id, amount_minor, currency, method, instrument, customer_ref, state, version"
                + " FROM payments WHERE id = ?",
            (rs, i) ->
                new PaymentRow(
                    rs.getObject("id", UUID.class),
                    rs.getObject("merchant_id", UUID.class),
                    rs.getLong("amount_minor"),
                    rs.getString("currency"),
                    PaymentMethod.fromDb(rs.getString("method")),
                    rs.getString("instrument"),
                    rs.getString("customer_ref"),
                    PaymentState.fromDb(rs.getString("state")),
                    rs.getInt("version")),
            id)
        .stream()
        .findFirst();
  }

  public List<AttemptRow> attempts(UUID paymentId) {
    return jdbc.query(
        "SELECT id, gateway, attempt_no, state FROM payment_attempts WHERE payment_id = ? ORDER BY attempt_no",
        (rs, i) ->
            new AttemptRow(
                rs.getObject("id", UUID.class),
                rs.getString("gateway"),
                rs.getInt("attempt_no"),
                rs.getString("state")),
        paymentId);
  }

  public Set<String> triedGateways(UUID paymentId) {
    return attempts(paymentId).stream().map(AttemptRow::gateway).collect(Collectors.toSet());
  }

  public Optional<UUID> activeAttempt(UUID paymentId) {
    return jdbc
        .queryForList(
            "SELECT id FROM payment_attempts WHERE payment_id = ? AND state IN ('pending','unknown')",
            UUID.class,
            paymentId)
        .stream()
        .findFirst();
  }

  /** Guarded state change; returns false if the payment is no longer in the state we expected. */
  public boolean transition(PaymentRow from, PaymentEvent event, String failureReason) {
    PaymentState to =
        StateMachine.next(from.state(), event)
            .orElseThrow(
                () -> new IllegalStateException("illegal " + event + " in " + from.state()));
    int rows =
        jdbc.update(
            "UPDATE payments SET state = ?, version = version + 1, updated_at = ?,"
                + " failure_reason = COALESCE(?, failure_reason)"
                + " WHERE id = ? AND state = ? AND version = ?",
            to.db(),
            Timestamp.from(Instant.now()),
            failureReason,
            from.id(),
            from.state().db(),
            from.version());
    if (rows == 1) {
      OutboxWriter.writeForState(jdbc, from.id(), null, to);
    }
    return rows == 1;
  }

  /** Inserts the next attempt as 'pending' and moves the payment routing -> attempt_pending. */
  public UUID startAttempt(PaymentRow routing, String gateway) {
    UUID attemptId = UuidV7Generator.generate();
    int no = attempts(routing.id()).size() + 1;
    Timestamp now = Timestamp.from(Instant.now());
    jdbc.update(
        "INSERT INTO payment_attempts (id, payment_id, gateway, attempt_no, state, created_at, updated_at)"
            + " VALUES (?,?,?,?,'pending',?,?)",
        attemptId,
        routing.id(),
        gateway,
        no,
        now,
        now);
    if (!transition(routing, PaymentEvent.GATEWAY_CHOSEN, null)) {
      throw new IllegalStateException("payment moved while choosing a gateway: " + routing.id());
    }
    return attemptId;
  }

  /** The JSON-ready view of a payment and its attempt timeline. */
  public Optional<Map<String, Object>> view(UUID id) {
    return jdbc
        .query(
            "SELECT id, state, amount_minor, currency, method, customer_ref, failure_reason, created_at"
                + " FROM payments WHERE id = ?",
            (rs, i) -> {
              Map<String, Object> m = new LinkedHashMap<>();
              m.put("id", rs.getObject("id", UUID.class).toString());
              m.put("state", rs.getString("state"));
              m.put("amount_minor", rs.getLong("amount_minor"));
              m.put("currency", rs.getString("currency"));
              m.put("method", rs.getString("method"));
              m.put("customer_ref", rs.getString("customer_ref"));
              m.put("failure_reason", rs.getString("failure_reason"));
              m.put("created_at", rs.getTimestamp("created_at").toInstant().toString());
              return m;
            },
            id)
        .stream()
        .findFirst()
        .map(m -> {
          m.put(
              "attempts",
              jdbc.query(
                  "SELECT id, gateway, attempt_no, state, gateway_ref, failure_code FROM payment_attempts"
                      + " WHERE payment_id = ? ORDER BY attempt_no",
                  (rs, i) -> {
                    Map<String, Object> a = new LinkedHashMap<>();
                    a.put("id", rs.getObject("id", UUID.class).toString());
                    a.put("gateway", rs.getString("gateway"));
                    a.put("attempt_no", rs.getInt("attempt_no"));
                    a.put("state", rs.getString("state"));
                    a.put("gateway_ref", rs.getString("gateway_ref"));
                    a.put("failure_code", rs.getString("failure_code"));
                    return a;
                  },
                  id));
          return m;
        });
  }
}
