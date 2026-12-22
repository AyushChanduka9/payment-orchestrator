package dev.payorch.worker.reversal;

import dev.payorch.core.Backoff;
import dev.payorch.engine.GatewayClients;
import dev.payorch.engine.Ledger;
import dev.payorch.engine.OutboxWriter;
import dev.payorch.gateway.GatewayClient;
import dev.payorch.gateway.ReversalCommand;
import dev.payorch.gateway.ReversalResult;
import dev.payorch.observability.LogContext;
import dev.payorch.observability.TraceSpan;
import java.util.List;
import java.util.UUID;
import java.util.random.RandomGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Undoes late or duplicate charges. Void first (cheap, only before settlement); if the gateway says
 * the window is closed, refund. The reversal's own id is the gateway idempotency key throughout, so
 * retrying after a timeout can never reverse twice. A reversal that keeps failing, or is refused
 * outright, goes to {@code needs_review}: the customer's money is still taken, so it is loud.
 */
public class ReversalExecutor {
  private static final Logger log = LoggerFactory.getLogger(ReversalExecutor.class);

  private record Due(
      UUID id,
      UUID paymentId,
      UUID attemptId,
      String gateway,
      String kind,
      long amountMinor,
      int tries,
      String traceparent) {}

  private final JdbcTemplate jdbc;
  private final TransactionTemplate tx;
  private final GatewayClients gateways;
  private final ReversalConfig config;
  private final RandomGenerator random;

  public ReversalExecutor(
      JdbcTemplate jdbc,
      TransactionTemplate tx,
      GatewayClients gateways,
      ReversalConfig config,
      RandomGenerator random) {
    this.jdbc = jdbc;
    this.tx = tx;
    this.gateways = gateways;
    this.config = config;
    this.random = random;
  }

  /** Executes every due reversal; returns how many it handled. */
  public int runOnce() {
    List<Due> due = claim();
    for (Due d : due) {
      try (TraceSpan span =
              TraceSpan.resume(d.traceparent(), "charge reversal").tag("gateway", d.gateway());
          LogContext ignored = LogContext.forAttempt(d.paymentId(), d.attemptId())) {
        execute(d);
      } catch (RuntimeException e) {
        log.warn("reversal {} failed unexpectedly; the claim lease will retry it", d.id(), e);
      }
    }
    return due.size();
  }

  private List<Due> claim() {
    return tx.execute(st -> {
      List<Due> rows =
          jdbc.query(
              "SELECT id, payment_id, attempt_id, gateway, kind, amount_minor, tries,"
                  + " (SELECT traceparent FROM payment_attempts a WHERE a.id = attempt_id) AS traceparent"
                  + " FROM reversals"
                  + " WHERE state = 'pending' AND next_try_at <= now()"
                  + " ORDER BY next_try_at LIMIT ? FOR UPDATE SKIP LOCKED",
              (rs, i) ->
                  new Due(
                      rs.getObject("id", UUID.class),
                      rs.getObject("payment_id", UUID.class),
                      rs.getObject("attempt_id", UUID.class),
                      rs.getString("gateway"),
                      rs.getString("kind"),
                      rs.getLong("amount_minor"),
                      rs.getInt("tries") + 1,
                      rs.getString("traceparent")),
              config.batchSize());
      for (Due d : rows) {
        jdbc.update(
            "UPDATE reversals SET tries = tries + 1, next_try_at = now() + make_interval(secs => ?),"
                + " updated_at = now() WHERE id = ?",
            config.claimLease().toMillis() / 1000.0,
            d.id());
      }
      return rows;
    });
  }

  private void execute(Due d) {
    GatewayClient client = gateways.get(d.gateway());
    ReversalCommand cmd = new ReversalCommand(d.id(), d.attemptId(), d.amountMinor());
    String kind = d.kind();
    ReversalResult result = kind.equals("void") ? client.voidCharge(cmd) : client.refund(cmd);
    if (result instanceof ReversalResult.WindowClosed && kind.equals("void")) {
      kind = "refund"; // already settled: a void is no longer possible
      jdbc.update("UPDATE reversals SET kind = 'refund' WHERE id = ?", d.id());
      result = client.refund(cmd);
    }
    switch (result) {
      case ReversalResult.Done done -> complete(d);
      case ReversalResult.Rejected r -> needsReview(d, "rejected: " + r.code());
      case ReversalResult.WindowClosed w -> needsReview(d, "refund reported a closed window");
      case ReversalResult.Unknown u -> {
        if (d.tries() >= config.maxTries()) {
          needsReview(d, "gave up after " + d.tries() + " tries; last: " + u.reason());
        } else {
          // At least the base delay, so a failing gateway is not hammered; jitter spreads the rest.
          long delay =
              Math.max(
                  config.retryBase().toMillis(),
                  Backoff.delayMs(
                      d.tries(),
                      config.retryBase().toMillis(),
                      config.retryCap().toMillis(),
                      random));
          jdbc.update(
              "UPDATE reversals SET next_try_at = now() + make_interval(secs => ?), last_error = ?,"
                  + " updated_at = now() WHERE id = ?",
              delay / 1000.0,
              u.reason(),
              d.id());
        }
      }
    }
  }

  private void complete(Due d) {
    tx.executeWithoutResult(st -> {
      int done =
          jdbc.update(
              "UPDATE reversals SET state = 'done', completed_at = now(), updated_at = now(),"
                  + " last_error = NULL WHERE id = ? AND state = 'pending'",
              d.id());
      if (done == 0) return; // another worker, retrying after our lease expired, finished it first
      String currency =
          jdbc.queryForObject(
              "SELECT currency FROM payments WHERE id = ?", String.class, d.paymentId());
      Ledger.lateChargeReversed(
          jdbc, d.id(), d.paymentId(), d.gateway(), currency, d.amountMinor());
      jdbc.update(
          "UPDATE payment_attempts SET state = 'reversed', updated_at = now() WHERE id = ? AND state = 'succeeded'",
          d.attemptId());
      OutboxWriter.write(
          jdbc,
          d.paymentId(),
          "payment.charge_reversed",
          "{\"payment_id\":\""
              + d.paymentId()
              + "\",\"attempt_id\":\""
              + d.attemptId()
              + "\",\"reversal_id\":\""
              + d.id()
              + "\"}");
    });
    log.info("reversed late charge: attempt={} reversal={}", d.attemptId(), d.id());
  }

  private void needsReview(Due d, String why) {
    tx.executeWithoutResult(st -> {
      int parked =
          jdbc.update(
              "UPDATE reversals SET state = 'needs_review', last_error = ?, updated_at = now()"
                  + " WHERE id = ? AND state = 'pending'",
              why,
              d.id());
      if (parked == 0) return; // another worker finished it
      OutboxWriter.write(
          jdbc,
          d.paymentId(),
          "payment.reversal_failed",
          "{\"payment_id\":\""
              + d.paymentId()
              + "\",\"attempt_id\":\""
              + d.attemptId()
              + "\",\"reversal_id\":\""
              + d.id()
              + "\"}");
    });
    log.error(
        "REVERSAL NEEDS A HUMAN: reversal={} attempt={} ({}). The customer's money is still taken.",
        d.id(),
        d.attemptId(),
        why);
  }
}
