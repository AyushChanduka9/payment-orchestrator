package dev.payorch.api.admin;

import dev.payorch.engine.PaymentRepository;
import java.sql.Timestamp;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/** Read-only views across merchants, for operators. Every list is bounded. */
public class PaymentExplorer {
  private static final int EXCEPTIONS = 100;

  private final JdbcTemplate jdbc;
  private final PaymentRepository payments;

  public PaymentExplorer(JdbcTemplate jdbc, PaymentRepository payments) {
    this.jdbc = jdbc;
    this.payments = payments;
  }

  /** Newest first. {@code query}: a payment id, an attempt id, or the merchant's reference. */
  public List<Map<String, Object>> search(String query, String state, int limit) {
    StringBuilder where = new StringBuilder("true");
    java.util.ArrayList<Object> args = new java.util.ArrayList<>();
    if (query != null) {
      UUID id = uuid(query);
      if (id != null) {
        where.append(
            " AND p.id IN (SELECT ?::uuid UNION SELECT payment_id FROM payment_attempts WHERE id = ?)");
        args.add(id);
        args.add(id);
      } else {
        where.append(" AND p.customer_ref = ?");
        args.add(query);
      }
    }
    if (state != null) {
      where.append(" AND p.state = ?");
      args.add(state);
    }
    args.add(limit);
    return rows(
        "SELECT p.id, p.state, p.amount_minor, p.currency, p.method, p.customer_ref, p.created_at,"
            + " (SELECT count(*) FROM payment_attempts a WHERE a.payment_id = p.id) AS attempts,"
            + " (SELECT gateway FROM payment_attempts a WHERE a.payment_id = p.id"
            + "  ORDER BY attempt_no DESC LIMIT 1) AS gateway"
            + " FROM payments p WHERE "
            + where
            + " ORDER BY p.id DESC LIMIT ?",
        args.toArray());
  }

  public Optional<Map<String, Object>> story(UUID id) {
    return payments
        .view(id)
        .map(payment -> {
          Map<String, Object> out = new LinkedHashMap<>();
          out.put("payment", payment);
          out.put("decisions", payments.decisions(id));
          out.put(
              "timeline",
              rows(
                  "SELECT event_type AS event, created_at AS at FROM outbox_events"
                      + " WHERE aggregate_id = ? ORDER BY id",
                  id));
          out.put(
              "webhooks",
              rows(
                  "SELECT w.gateway, w.event_type, w.result, w.received_at, w.attempt_id"
                      + " FROM inbound_webhook_events w JOIN payment_attempts a ON a.id = w.attempt_id"
                      + " WHERE a.payment_id = ? ORDER BY w.id",
                  id));
          out.put(
              "ledger",
              rows(
                  "SELECT j.event, e.account, e.side, e.amount_minor, j.currency, j.created_at"
                      + " FROM ledger_journals j JOIN ledger_entries e ON e.journal_id = j.id"
                      + " WHERE j.payment_id = ? ORDER BY j.id, e.line_no",
                  id));
          out.put(
              "reversals",
              rows(
                  "SELECT id, attempt_id, gateway, reason, kind, state, amount_minor, tries, last_error,"
                      + " created_at, completed_at FROM reversals WHERE payment_id = ? ORDER BY id",
                  id));
          out.put(
              "trace_id",
              jdbc.queryForObject(
                  "SELECT split_part(COALESCE(traceparent, (SELECT traceparent FROM payment_attempts"
                      + " WHERE payment_id = p.id ORDER BY attempt_no LIMIT 1)), '-', 2)"
                      + " FROM payments p WHERE id = ?",
                  String.class,
                  id));
          return out;
        });
  }

  /** Everything a person should look at. */
  public Map<String, Object> exceptions() {
    Map<String, Object> out = new LinkedHashMap<>();
    out.put(
        "needs_review",
        rows(
            "SELECT * FROM (SELECT 'payment' AS kind, id AS payment_id, amount_minor, currency,"
                + " NULL::text AS detail, updated_at AS since FROM payments WHERE state = 'needs_review'"
                + " UNION ALL SELECT 'refund', r.payment_id, r.amount_minor, p.currency, r.failure_code,"
                + " r.updated_at FROM refunds r JOIN payments p ON p.id = r.payment_id"
                + " WHERE r.state = 'needs_review'"
                + " UNION ALL SELECT 'reversal', r.payment_id, r.amount_minor, p.currency, r.last_error,"
                + " r.updated_at FROM reversals r JOIN payments p ON p.id = r.payment_id"
                + " WHERE r.state = 'needs_review') x ORDER BY since DESC LIMIT ?",
            EXCEPTIONS));
    out.put(
        "unexpected_charges",
        rows(
            "SELECT r.payment_id, r.attempt_id, r.gateway, r.reason, r.state, r.amount_minor, p.currency,"
                + " r.created_at, r.completed_at FROM reversals r JOIN payments p ON p.id = r.payment_id"
                + " ORDER BY r.id DESC LIMIT ?",
            EXCEPTIONS));
    out.put(
        "reconciliation",
        rows(
            "SELECT e.gateway, e.settlement_date::text AS settlement_date, e.exception_type, e.subject,"
                + " a.payment_id, e.details::text AS details, e.first_seen_at"
                + " FROM recon_exceptions e LEFT JOIN payment_attempts a ON a.id = e.attempt_id"
                + " WHERE e.resolved_at IS NULL ORDER BY e.first_seen_at DESC LIMIT ?",
            EXCEPTIONS));
    return out;
  }

  /** Rows as JSON-ready maps, times as ISO-8601 strings. */
  private List<Map<String, Object>> rows(String sql, Object... args) {
    List<Map<String, Object>> rows = jdbc.queryForList(sql, args);
    for (Map<String, Object> row : rows) {
      row.replaceAll((k, v) -> v instanceof Timestamp t ? t.toInstant().toString() : v);
    }
    return rows;
  }

  private static UUID uuid(String s) {
    try {
      return UUID.fromString(s);
    } catch (IllegalArgumentException e) {
      return null;
    }
  }
}
