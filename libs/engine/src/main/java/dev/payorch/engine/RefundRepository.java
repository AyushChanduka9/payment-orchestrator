package dev.payorch.engine;

import dev.payorch.core.PaymentEvent;
import dev.payorch.core.UuidV7Generator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The life of a refund. Every method must run INSIDE a transaction: the refund, the reserved
 * amount, the ledger and the outbox event change together or not at all.
 *
 * <pre>
 *   request:  money reserved, merchant's balance reduced     (pending)
 *   succeed:  the gateway confirmed it                       (succeeded)
 *   fail:     the gateway definitely refused; money released (failed)
 *   park:     we never learned; money STAYS reserved         (needs_review)
 * </pre>
 */
public class RefundRepository {
  private final JdbcTemplate jdbc;
  private final PaymentRepository payments;

  public RefundRepository(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
    this.payments = new PaymentRepository(jdbc, EngineMetrics.NONE);
  }

  private record Refund(
      UUID id, UUID payment, UUID merchant, String gateway, String currency, long amount) {}

  /**
   * Reserves the amount and creates a pending refund. The check and the reservation are ONE UPDATE
   * statement, so two simultaneous refunds queue on the row and the second sees the first.
   *
   * @return empty if the payment is not captured or has less than this left to refund
   */
  public Optional<UUID> request(UUID payment, long amountMinor) {
    int reserved =
        jdbc.update(
            "UPDATE payments SET refund_reserved_minor = refund_reserved_minor + ?, updated_at = now()"
                + " WHERE id = ? AND state = 'captured' AND refund_reserved_minor + ? <= amount_minor",
            amountMinor,
            payment,
            amountMinor);
    if (reserved == 0) return Optional.empty();
    UUID id = UuidV7Generator.generate();
    jdbc.update(
        "INSERT INTO refunds (id, payment_id, attempt_id, gateway, amount_minor, next_try_at,"
            + " created_at, updated_at) SELECT ?, p.id, a.id, a.gateway, ?, now(), now(), now()"
            + " FROM payments p JOIN payment_attempts a ON a.id = p.captured_attempt_id WHERE p.id = ?",
        id,
        amountMinor,
        payment);
    Refund r = load(id);
    Ledger.refundRequested(jdbc, id, payment, r.merchant(), r.currency(), amountMinor);
    event(r, "refund.created");
    return Optional.of(id);
  }

  /** Does nothing if the refund is no longer pending (another worker finished it). */
  public void succeed(UUID id, String gatewayRef) {
    Refund r = lock(id);
    if (!leavePending(id, "succeeded", gatewayRef, null)) return;
    Ledger.refundSucceeded(
        jdbc, id, r.payment(), r.merchant(), r.gateway(), r.currency(), r.amount());
    event(r, "refund.succeeded");
    boolean allReturned =
        Boolean.TRUE.equals(
            jdbc.queryForObject(
                "SELECT p.amount_minor = (SELECT sum(amount_minor) FROM refunds"
                    + " WHERE payment_id = p.id AND state = 'succeeded') FROM payments p WHERE p.id = ?",
                Boolean.class,
                r.payment()));
    if (allReturned
        && !payments.transition(
            payments.find(r.payment()).orElseThrow(), PaymentEvent.REFUND, null)) {
      throw new IllegalStateException("payment moved while locked: " + r.payment());
    }
  }

  public void fail(UUID id, String code) {
    Refund r = lock(id);
    if (!leavePending(id, "failed", null, code)) return;
    jdbc.update(
        "UPDATE payments SET refund_reserved_minor = refund_reserved_minor - ?, updated_at = now()"
            + " WHERE id = ?",
        r.amount(),
        r.payment());
    Ledger.refundFailed(jdbc, id, r.payment(), r.merchant(), r.currency(), r.amount());
    event(r, "refund.failed");
  }

  public void park(UUID id, String why) {
    Refund r = lock(id);
    if (leavePending(id, "needs_review", null, why)) event(r, "refund.needs_review");
  }

  /** JSON-ready refunds of a payment, oldest first. */
  public static List<Map<String, Object>> view(JdbcTemplate jdbc, UUID payment) {
    return jdbc.query(
        "SELECT id, amount_minor, state, failure_code, created_at FROM refunds WHERE payment_id = ?"
            + " ORDER BY created_at, id",
        (rs, i) -> {
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("id", rs.getObject("id", UUID.class).toString());
          m.put("amount_minor", rs.getLong("amount_minor"));
          m.put("state", rs.getString("state"));
          m.put("failure_code", rs.getString("failure_code"));
          m.put("created_at", rs.getTimestamp("created_at").toInstant().toString());
          return m;
        },
        payment);
  }

  /** Locks the PAYMENT row, so two refunds of one payment cannot both miss "all returned". */
  private Refund lock(UUID id) {
    Refund r = load(id);
    jdbc.queryForObject("SELECT id FROM payments WHERE id = ? FOR UPDATE", UUID.class, r.payment());
    return r;
  }

  private boolean leavePending(UUID id, String state, String gatewayRef, String code) {
    return jdbc.update(
            "UPDATE refunds SET state = ?, gateway_ref = ?, failure_code = ?, updated_at = now(),"
                + " completed_at = now() WHERE id = ? AND state = 'pending'",
            state,
            gatewayRef,
            code,
            id)
        == 1;
  }

  private Refund load(UUID id) {
    return jdbc.queryForObject(
        "SELECT r.id, r.payment_id, p.merchant_id, r.gateway, p.currency, r.amount_minor"
            + " FROM refunds r JOIN payments p ON p.id = r.payment_id WHERE r.id = ?",
        (rs, i) ->
            new Refund(
                rs.getObject(1, UUID.class),
                rs.getObject(2, UUID.class),
                rs.getObject(3, UUID.class),
                rs.getString(4),
                rs.getString(5),
                rs.getLong(6)),
        id);
  }

  private void event(Refund r, String type) {
    OutboxWriter.write(
        jdbc,
        r.payment(),
        type,
        "{\"payment_id\":\""
            + r.payment()
            + "\",\"refund_id\":\""
            + r.id()
            + "\",\"amount_minor\":"
            + r.amount()
            + "}");
  }
}
