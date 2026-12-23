package dev.payorch.engine;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import dev.payorch.core.PaymentEvent;
import dev.payorch.core.PaymentMethod;
import dev.payorch.core.PaymentState;
import dev.payorch.core.StateMachine;
import dev.payorch.core.UuidV7Generator;
import dev.payorch.observability.TraceSpan;
import dev.payorch.routing.RoutingDecision;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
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

  public record AttemptRow(
      UUID id, String gateway, int attemptNo, String state, boolean wasUnknown) {}

  /** Another thread moved the payment on between our read and our write. */
  public static final class LostRace extends RuntimeException {
    LostRace(UUID paymentId) {
      super("payment moved while choosing a gateway: " + paymentId);
    }
  }

  private static final ObjectMapper JSON =
      new ObjectMapper().setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);

  private final JdbcTemplate jdbc;
  private final EngineMetrics metrics;

  public PaymentRepository(JdbcTemplate jdbc, EngineMetrics metrics) {
    this.jdbc = jdbc;
    this.metrics = metrics;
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
    jdbc.update(
        "INSERT INTO payments (id, merchant_id, amount_minor, currency, method, instrument,"
            + " customer_ref, metadata, traceparent, state, created_at, updated_at)"
            + " VALUES (?,?,?,?,?,?,?,?::jsonb,?,'created', now(), now())",
        id,
        merchantId,
        r.amountMinor(),
        r.currency(),
        r.method(),
        r.instrument(),
        r.customerRef(),
        json(r.metadata() == null ? Map.of() : r.metadata()),
        TraceSpan.currentTraceparent());
  }

  private static String json(Object o) {
    try {
      return JSON.writeValueAsString(o);
    } catch (JsonProcessingException e) {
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
        "SELECT id, gateway, attempt_no, state, unknown_at IS NOT NULL AS was_unknown"
            + " FROM payment_attempts WHERE payment_id = ? ORDER BY attempt_no",
        (rs, i) ->
            new AttemptRow(
                rs.getObject("id", UUID.class),
                rs.getString("gateway"),
                rs.getInt("attempt_no"),
                rs.getString("state"),
                rs.getBoolean("was_unknown")),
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
            "UPDATE payments SET state = ?, version = version + 1, updated_at = now(),"
                + " failure_reason = COALESCE(?, failure_reason)"
                + " WHERE id = ? AND state = ? AND version = ?",
            to.db(),
            failureReason,
            from.id(),
            from.state().db(),
            from.version());
    if (rows == 1) {
      OutboxWriter.writeForState(jdbc, from.id(), null, to);
      metrics.paymentReached(to, from.method());
    }
    return rows == 1;
  }

  /**
   * Inserts the next attempt as 'pending' with the decision behind it, and moves the payment
   * routing -> attempt_pending. One transaction, so no attempt exists without its explanation.
   */
  public UUID startAttempt(PaymentRow routing, RoutingDecision decision) {
    // First, because it shows whether somebody else was faster. Counting the attempts of a payment
    // that has moved on would give a number that the database rightly refuses.
    if (!transition(routing, PaymentEvent.GATEWAY_CHOSEN, null)) {
      throw new LostRace(routing.id());
    }
    UUID attemptId = UuidV7Generator.generate();
    int no = attempts(routing.id()).size() + 1;
    jdbc.update(
        "INSERT INTO payment_attempts (id, payment_id, gateway, attempt_no, state, traceparent, created_at, updated_at)"
            + " VALUES (?,?,?,?,'pending',?, now(), now())",
        attemptId,
        routing.id(),
        decision.chosen(),
        no,
        TraceSpan.currentTraceparent());
    jdbc.update(
        "INSERT INTO routing_decisions (attempt_id, strategy, gateway, reason, exploration,"
            + " stats_available, candidates, created_at) VALUES (?,?,?,?,?,?,?::jsonb, now())",
        attemptId,
        decision.strategy().db(),
        decision.chosen(),
        decision.reason(),
        decision.exploration(),
        decision.statsAvailable(),
        json(decision.candidates()));
    return attemptId;
  }

  /** Why each attempt went where it did, in attempt order, JSON-ready. */
  public List<Map<String, Object>> decisions(UUID paymentId) {
    return jdbc.query(
        "SELECT a.id, a.attempt_no, a.state, a.unknown_at, d.strategy, d.gateway, d.reason, d.exploration,"
            + " d.stats_available, d.candidates, d.created_at, r.kind, r.said_no_at, r.wait_seconds,"
            + " r.wait_reason, r.seen_refusals, r.seen_missed, r.risk_bound, r.risk_limit,"
            + " r.believed_at, r.charged_at"
            + " FROM routing_decisions d JOIN payment_attempts a ON a.id = d.attempt_id"
            + " LEFT JOIN gateway_refusals r ON r.attempt_id = a.id"
            + " WHERE a.payment_id = ? ORDER BY a.attempt_no",
        (rs, i) -> {
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("attempt_id", rs.getObject("id", UUID.class).toString());
          m.put("attempt_no", rs.getInt("attempt_no"));
          m.put("attempt_state", rs.getString("state"));
          m.put("attempt_was_unknown", rs.getTimestamp("unknown_at") != null);
          m.put("gateway", rs.getString("gateway"));
          m.put("strategy", rs.getString("strategy"));
          m.put("reason", rs.getString("reason"));
          m.put("exploration", rs.getBoolean("exploration"));
          m.put("stats_available", rs.getBoolean("stats_available"));
          try {
            m.put("candidates", JSON.readTree(rs.getString("candidates")));
          } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
          }
          m.put("decided_at", rs.getTimestamp("created_at").toInstant().toString());
          m.put("refusal", refusal(rs));
          return m;
        },
        paymentId);
  }

  /** What the gateway's "not charged" was worth to us, or null if it never said that. */
  private static Map<String, Object> refusal(ResultSet rs) throws SQLException {
    if (rs.getString("kind") == null) return null;
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("kind", rs.getString("kind"));
    m.put("said_no_at", rs.getTimestamp("said_no_at").toInstant().toString());
    m.put("wait_seconds", rs.getInt("wait_seconds"));
    m.put("wait_reason", rs.getString("wait_reason"));
    m.put("seen_refusals", rs.getLong("seen_refusals"));
    m.put("seen_missed", rs.getLong("seen_missed"));
    m.put("risk_bound", rs.getDouble("risk_bound"));
    m.put("risk_limit", rs.getDouble("risk_limit"));
    Timestamp believed = rs.getTimestamp("believed_at");
    m.put("believed_at", believed == null ? null : believed.toInstant().toString());
    m.put("taken_back", rs.getTimestamp("charged_at") != null);
    return m;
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
          m.put("refunds", RefundRepository.view(jdbc, id));
          return m;
        });
  }
}
