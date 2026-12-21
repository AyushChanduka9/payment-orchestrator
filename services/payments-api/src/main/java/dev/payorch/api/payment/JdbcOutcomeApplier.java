package dev.payorch.api.payment;

import dev.payorch.core.AttemptState;
import dev.payorch.core.OutcomeDecider;
import dev.payorch.core.OutcomeDecision;
import dev.payorch.core.PaymentState;
import java.sql.Timestamp;
import java.time.Instant;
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

  public JdbcOutcomeApplier(JdbcTemplate jdbc, TransactionTemplate tx) {
    this.jdbc = jdbc;
    this.tx = tx;
  }

  @Override
  public ApplyResult applyAttemptOutcome(UUID attemptId, OutcomeReport report) {
    return tx.execute(status -> apply(attemptId, report));
  }

  private record Locked(UUID paymentId, PaymentState state, int version) {}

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
            "SELECT id, state, version FROM payments WHERE id = ? FOR UPDATE",
            (rs, i) ->
                new Locked(
                    rs.getObject("id", UUID.class),
                    PaymentState.fromDb(rs.getString("state")),
                    rs.getInt("version")),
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
    };
  }

  private ApplyResult applyChange(
      Locked payment,
      UUID attemptId,
      AttemptState oldAttempt,
      OutcomeReport report,
      OutcomeDecision.Apply a) {
    Timestamp now = Timestamp.from(Instant.now());
    boolean settled = a.newAttempt() != AttemptState.UNKNOWN;

    int attemptRows =
        jdbc.update(
            "UPDATE payment_attempts SET state = ?, gateway_ref = COALESCE(?, gateway_ref),"
                + " failure_class = ?, failure_code = ?, updated_at = ?,"
                + " completed_at = CASE WHEN ? THEN ? ELSE completed_at END"
                + " WHERE id = ? AND state = ?",
            a.newAttempt().db(),
            report.gatewayRef(),
            failureClass(a.newAttempt()),
            report.code(),
            now,
            settled,
            now,
            attemptId,
            oldAttempt.db());

    String failureReason =
        a.newPayment() == PaymentState.FAILED
            ? (a.newAttempt() == AttemptState.DECLINED ? "declined" : "failed")
            : null;
    int paymentRows =
        jdbc.update(
            "UPDATE payments SET state = ?, version = version + 1, updated_at = ?,"
                + " captured_attempt_id = CASE WHEN ? THEN ? ELSE captured_attempt_id END,"
                + " failure_reason = COALESCE(?, failure_reason)"
                + " WHERE id = ? AND state = ? AND version = ?",
            a.newPayment().db(),
            now,
            a.newPayment() == PaymentState.CAPTURED,
            attemptId,
            failureReason,
            payment.paymentId(),
            payment.state().db(),
            payment.version());

    if (attemptRows != 1 || paymentRows != 1) {
      // Cannot happen while we hold the row lock; if it does, undo everything rather than guess.
      throw new IllegalStateException(
          "guarded update missed: attempt rows=" + attemptRows + " payment rows=" + paymentRows);
    }
    OutboxWriter.writeForState(jdbc, payment.paymentId(), attemptId, a.newPayment());
    return new ApplyResult(ApplyResult.Kind.APPLIED, a.newPayment(), report.source());
  }

  private static String failureClass(AttemptState s) {
    return switch (s) {
      case DECLINED -> "hard";
      case FAILED -> "soft";
      default -> null;
    };
  }
}
