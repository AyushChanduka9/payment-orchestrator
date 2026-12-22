package dev.payorch.engine;

import dev.payorch.core.AttemptState;
import dev.payorch.core.OutcomeDecider;
import dev.payorch.core.OutcomeDecision;
import dev.payorch.core.PaymentState;
import dev.payorch.core.UuidV7Generator;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Applies an attempt outcome in ONE short transaction:
 *
 * <ol>
 *   <li>lock the payment row ({@code FOR UPDATE}): concurrent reporters for the same payment queue
 *       up here, so they see each other's committed result;
 *   <li>re-read the attempt AFTER the lock, ask the pure {@link OutcomeDecider};
 *   <li>guarded updates ({@code WHERE state = expected [AND version = expected]}) as a second line
 *       of defence: if either touches 0 rows something is badly wrong, so we roll back;
 *   <li>write the outbox event in the same transaction, so "state changed" and "event exists" can
 *       never disagree.
 * </ol>
 */
public class JdbcOutcomeApplier implements OutcomeApplier {
  private static final Logger log = LoggerFactory.getLogger(JdbcOutcomeApplier.class);

  private final JdbcTemplate jdbc;
  private final TransactionTemplate tx;

  private final java.time.Duration resolutionDeadline;
  private final java.time.Duration firstCheckDelay;

  public JdbcOutcomeApplier(JdbcTemplate jdbc, TransactionTemplate tx) {
    this(jdbc, tx, java.time.Duration.ofSeconds(60), java.time.Duration.ofSeconds(1));
  }

  /**
   * @param resolutionDeadline how long a payment may stay {@code resolving} before it needs a human
   * @param firstCheckDelay how long after going unknown the worker first asks the gateway
   */
  public JdbcOutcomeApplier(
      JdbcTemplate jdbc,
      TransactionTemplate tx,
      java.time.Duration resolutionDeadline,
      java.time.Duration firstCheckDelay) {
    this.jdbc = jdbc;
    this.tx = tx;
    this.resolutionDeadline = resolutionDeadline;
    this.firstCheckDelay = firstCheckDelay;
  }

  @Override
  public ApplyResult applyAttemptOutcome(UUID attemptId, OutcomeReport report) {
    return tx.execute(status -> apply(attemptId, report));
  }

  private record Locked(
      UUID paymentId,
      PaymentState state,
      int version,
      UUID capturedAttemptId,
      UUID merchantId,
      long amountMinor,
      String currency) {}

  private ApplyResult apply(UUID attemptId, OutcomeReport report) {
    List<UUID> owner =
        jdbc.queryForList(
            "SELECT payment_id FROM payment_attempts WHERE id = ?", UUID.class, attemptId);
    if (owner.isEmpty()) {
      return new ApplyResult(ApplyResult.Kind.UNKNOWN_ATTEMPT, null, "no such attempt");
    }
    UUID paymentId = owner.get(0);

    Locked payment =
        jdbc.queryForObject(
            "SELECT id, state, version, captured_attempt_id, merchant_id, amount_minor, currency"
                + " FROM payments WHERE id = ? FOR UPDATE",
            (rs, i) ->
                new Locked(
                    rs.getObject("id", UUID.class),
                    PaymentState.fromDb(rs.getString("state")),
                    rs.getInt("version"),
                    rs.getObject("captured_attempt_id", UUID.class),
                    rs.getObject("merchant_id", UUID.class),
                    rs.getLong("amount_minor"),
                    rs.getString("currency")),
            paymentId);
    AttemptState attempt =
        AttemptState.fromDb(
            jdbc.queryForObject(
                "SELECT state FROM payment_attempts WHERE id = ?", String.class, attemptId));

    OutcomeDecision decision = OutcomeDecider.decide(payment.state(), attempt, report.outcome());
    return switch (decision) {
      case OutcomeDecision.Duplicate d ->
          new ApplyResult(ApplyResult.Kind.DUPLICATE, payment.state(), "already known");
      case OutcomeDecision.Conflict c -> {
        log.error(
            "outcome conflict: payment={} attempt={} payment_state={} attempt_state={} incoming={} source={} reason={}",
            paymentId,
            attemptId,
            payment.state(),
            attempt,
            report.outcome(),
            report.source(),
            c.reason());
        yield new ApplyResult(ApplyResult.Kind.CONFLICT, payment.state(), c.reason());
      }
      case OutcomeDecision.Apply a -> applyChange(payment, attemptId, attempt, report, a);
      case OutcomeDecision.LateSuccess l -> lateSuccess(payment, attemptId, attempt, report, l);
    };
  }

  private ApplyResult applyChange(
      Locked payment,
      UUID attemptId,
      AttemptState oldAttempt,
      OutcomeReport report,
      OutcomeDecision.Apply a) {
    // All times come from the DATABASE clock (now()), never the JVM's: they are compared against
    // now() in SQL by the worker, and the two clocks are not guaranteed to agree.
    boolean settled = a.newAttempt() != AttemptState.UNKNOWN;

    int attemptRows =
        jdbc.update(
            "UPDATE payment_attempts SET state = ?, gateway_ref = COALESCE(?, gateway_ref), fee_minor = ?,"
                + " failure_class = ?, failure_code = ?, updated_at = now(),"
                + " completed_at = CASE WHEN ? THEN now() ELSE completed_at END,"
                + " next_check_at = CASE WHEN ? THEN now() + make_interval(secs => ?) ELSE NULL END"
                + " WHERE id = ? AND state = ?",
            a.newAttempt().db(),
            report.gatewayRef(),
            a.newAttempt() == AttemptState.SUCCEEDED ? report.feeMinor() : null,
            failureClass(a.newAttempt()),
            report.code(),
            settled,
            a.newAttempt() == AttemptState.UNKNOWN,
            firstCheckDelay.toMillis() / 1000.0,
            attemptId,
            oldAttempt.db());

    String failureReason =
        a.newPayment() == PaymentState.FAILED
            ? (a.newAttempt() == AttemptState.DECLINED ? "declined" : "failed")
            : null;
    int paymentRows =
        jdbc.update(
            "UPDATE payments SET state = ?, version = version + 1, updated_at = now(),"
                + " captured_attempt_id = CASE WHEN ? THEN ? ELSE captured_attempt_id END,"
                + " failure_reason = COALESCE(?, failure_reason),"
                + " resolve_deadline = CASE WHEN ? THEN now() + make_interval(secs => ?) ELSE resolve_deadline END"
                + " WHERE id = ? AND state = ? AND version = ?",
            a.newPayment().db(),
            a.newPayment() == PaymentState.CAPTURED,
            attemptId,
            failureReason,
            a.newPayment() == PaymentState.RESOLVING,
            resolutionDeadline.toMillis() / 1000.0,
            payment.paymentId(),
            payment.state().db(),
            payment.version());

    if (attemptRows != 1 || paymentRows != 1) {
      // Cannot happen while we hold the row lock; if it does, undo everything rather than guess.
      throw new IllegalStateException(
          "guarded update missed: attempt rows=" + attemptRows + " payment rows=" + paymentRows);
    }
    if (a.newAttempt() == AttemptState.SUCCEEDED) {
      Ledger.capture(
          jdbc,
          attemptId,
          payment.paymentId(),
          gatewayOf(attemptId),
          payment.merchantId(),
          money(payment, report));
    }
    OutboxWriter.writeForState(jdbc, payment.paymentId(), attemptId, a.newPayment());
    return new ApplyResult(ApplyResult.Kind.APPLIED, a.newPayment(), report.source());
  }

  /**
   * The gateway charged an attempt we had recorded as not charged. The payment keeps the state the
   * merchant was told; we record the charge as succeeded and schedule its reversal, all in this
   * transaction, so a crash can never leave a real charge with no reversal queued.
   */
  private ApplyResult lateSuccess(
      Locked payment,
      UUID attemptId,
      AttemptState oldAttempt,
      OutcomeReport report,
      OutcomeDecision.LateSuccess late) {
    boolean doubleCharge =
        (payment.state() == PaymentState.CAPTURED || payment.state() == PaymentState.REFUNDED)
            && payment.capturedAttemptId() != null
            && !payment.capturedAttemptId().equals(attemptId);
    String reason = doubleCharge ? "double_charge" : "late_success";
    String gateway = gatewayOf(attemptId);

    int updated =
        jdbc.update(
            "UPDATE payment_attempts SET state = 'succeeded', gateway_ref = COALESCE(?, gateway_ref),"
                + " fee_minor = ?, updated_at = now(), completed_at = now() WHERE id = ? AND state = ?",
            report.gatewayRef(),
            report.feeMinor(),
            attemptId,
            oldAttempt.db());
    if (updated != 1) {
      throw new IllegalStateException("guarded update missed for late success on " + attemptId);
    }
    UUID reversalId = UuidV7Generator.generate();
    jdbc.update(
        "INSERT INTO reversals (id, payment_id, attempt_id, gateway, reason, amount_minor, next_try_at,"
            + " created_at, updated_at) VALUES (?,?,?,?,?,?, now(), now(), now())",
        reversalId,
        payment.paymentId(),
        attemptId,
        gateway,
        reason,
        payment.amountMinor());
    Ledger.lateCharge(jdbc, attemptId, payment.paymentId(), gateway, money(payment, report));
    OutboxWriter.write(
        jdbc,
        payment.paymentId(),
        doubleCharge ? "payment.double_charge_detected" : "payment.late_success_detected",
        "{\"payment_id\":\""
            + payment.paymentId()
            + "\",\"attempt_id\":\""
            + attemptId
            + "\",\"reversal_id\":\""
            + reversalId
            + "\",\"reason\":\""
            + reason
            + "\"}");
    log.error(
        "{}: payment={} state={} attempt={} gateway={} source={} ({}). Reversal {} scheduled.",
        doubleCharge ? "DOUBLE CHARGE DETECTED" : "LATE SUCCESS DETECTED",
        payment.paymentId(),
        payment.state(),
        attemptId,
        gateway,
        report.source(),
        late.reason(),
        reversalId);
    return new ApplyResult(ApplyResult.Kind.LATE_SUCCESS, payment.state(), reason);
  }

  private String gatewayOf(UUID attemptId) {
    return jdbc.queryForObject(
        "SELECT gateway FROM payment_attempts WHERE id = ?", String.class, attemptId);
  }

  /** A gateway that reports no fee is booked as fee 0; reconciliation flags it if that is wrong. */
  private static Ledger.Money money(Locked payment, OutcomeReport report) {
    long fee = report.feeMinor() == null ? 0 : report.feeMinor();
    return new Ledger.Money(payment.amountMinor(), fee, payment.currency());
  }

  private static String failureClass(AttemptState s) {
    return switch (s) {
      case DECLINED -> "hard";
      case FAILED -> "soft";
      default -> null;
    };
  }
}
