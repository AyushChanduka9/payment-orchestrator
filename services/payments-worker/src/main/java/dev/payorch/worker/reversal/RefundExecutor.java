package dev.payorch.worker.reversal;

import dev.payorch.core.Backoff;
import dev.payorch.engine.GatewayClients;
import dev.payorch.engine.RefundRepository;
import dev.payorch.gateway.ReversalCommand;
import dev.payorch.gateway.ReversalResult;
import dev.payorch.observability.TraceSpan;
import java.util.List;
import java.util.UUID;
import java.util.random.RandomGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Carries out pending merchant refunds, the same way {@link ReversalExecutor} undoes late charges:
 * claim with a lease in a short transaction, call the gateway with no transaction open, record the
 * result. The refund's own id is the gateway idempotency key on every try.
 *
 * <p>The difference is what a refusal means. Here it is a clean answer (nothing moved), so the
 * merchant gets the money back. Not knowing is never treated as a refusal.
 */
public class RefundExecutor {
  private static final Logger log = LoggerFactory.getLogger(RefundExecutor.class);

  private record Due(
      UUID id, UUID attemptId, String gateway, long amountMinor, int tries, String traceparent) {}

  private final JdbcTemplate jdbc;
  private final TransactionTemplate tx;
  private final GatewayClients gateways;
  private final ReversalConfig config;
  private final RandomGenerator random;
  private final RefundRepository refunds;

  public RefundExecutor(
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
    this.refunds = new RefundRepository(jdbc);
  }

  /** Executes every due refund; returns how many it handled. */
  public int runOnce() {
    List<Due> due = claim();
    for (Due d : due) {
      try (TraceSpan span =
          TraceSpan.resume(d.traceparent(), "merchant refund")
              .tag("gateway", d.gateway())
              .attempt(d.attemptId())) {
        execute(d);
      } catch (RuntimeException e) {
        log.warn("refund {} failed unexpectedly; the claim lease will retry it", d.id(), e);
      }
    }
    return due.size();
  }

  private List<Due> claim() {
    return jdbc.query(
        "UPDATE refunds SET tries = tries + 1, next_try_at = now() + make_interval(secs => ?),"
            + " updated_at = now() WHERE id IN (SELECT id FROM refunds WHERE state = 'pending'"
            + " AND next_try_at <= now() ORDER BY next_try_at LIMIT ? FOR UPDATE SKIP LOCKED)"
            + " RETURNING id, attempt_id, gateway, amount_minor, tries,"
            + " (SELECT traceparent FROM payment_attempts a WHERE a.id = attempt_id) AS traceparent",
        (rs, i) ->
            new Due(
                rs.getObject("id", UUID.class),
                rs.getObject("attempt_id", UUID.class),
                rs.getString("gateway"),
                rs.getLong("amount_minor"),
                rs.getInt("tries"),
                rs.getString("traceparent")),
        config.claimLease().toMillis() / 1000.0,
        config.batchSize());
  }

  private void execute(Due d) {
    ReversalResult result =
        gateways
            .get(d.gateway())
            .refund(new ReversalCommand(d.id(), d.attemptId(), d.amountMinor()));
    switch (result) {
      case ReversalResult.Done done ->
          tx.executeWithoutResult(st -> refunds.succeed(d.id(), done.gatewayRef()));
      case ReversalResult.Rejected r -> {
        log.warn("gateway {} refused refund {}: {}", d.gateway(), d.id(), r.code());
        tx.executeWithoutResult(st -> refunds.fail(d.id(), r.code()));
      }
      case ReversalResult.WindowClosed w -> park(d, "refund reported a closed window");
      case ReversalResult.Unknown u -> {
        if (d.tries() >= config.maxTries()) {
          park(d, "gave up after " + d.tries() + " tries; last: " + u.reason());
        } else {
          retryLater(d);
        }
      }
    }
  }

  private void retryLater(Due d) {
    long base = config.retryBase().toMillis();
    long delay =
        Math.max(base, Backoff.delayMs(d.tries(), base, config.retryCap().toMillis(), random));
    jdbc.update(
        "UPDATE refunds SET next_try_at = now() + make_interval(secs => ?), updated_at = now()"
            + " WHERE id = ? AND state = 'pending'",
        delay / 1000.0,
        d.id());
  }

  private void park(Due d, String why) {
    tx.executeWithoutResult(st -> refunds.park(d.id(), why));
    log.error("REFUND NEEDS A HUMAN: refund={} attempt={} ({})", d.id(), d.attemptId(), why);
  }
}
