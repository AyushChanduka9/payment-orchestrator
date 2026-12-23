package dev.payorch.worker.resolver;

import dev.payorch.core.AttemptOutcome;
import dev.payorch.core.StatusReport;
import dev.payorch.engine.GatewayClients;
import dev.payorch.engine.OutcomeApplier;
import dev.payorch.engine.OutcomeReport;
import dev.payorch.engine.RefusalBook;
import dev.payorch.observability.LogContext;
import dev.payorch.observability.TraceSpan;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Keeps asking about attempts that a gateway said it did not charge, after the payment has moved
 * on. Two reasons: a charge that happens anyway is found and sent back even if its webhook is lost,
 * and whether the gateway kept its word is what the failover wait is learned from.
 *
 * <p>Claimed with a lease and {@code SKIP LOCKED}, like the checks of the {@link
 * StatusResolverJob}; the gateway call happens with no transaction open.
 */
public class RefusalFollowUpJob {
  private static final Logger log = LoggerFactory.getLogger(RefusalFollowUpJob.class);

  /** A dead worker's claim, and how long an unanswered question waits before it is asked again. */
  private static final Duration AGAIN = Duration.ofSeconds(15);

  private record Due(UUID attemptId, UUID paymentId, String gateway, String traceparent) {}

  private final JdbcTemplate jdbc;
  private final TransactionTemplate tx;
  private final OutcomeApplier applier;
  private final GatewayClients gateways;
  private final RefusalBook refusals;
  private final int batchSize;

  public RefusalFollowUpJob(
      JdbcTemplate jdbc,
      TransactionTemplate tx,
      OutcomeApplier applier,
      GatewayClients gateways,
      RefusalBook refusals,
      int batchSize) {
    this.jdbc = jdbc;
    this.tx = tx;
    this.applier = applier;
    this.gateways = gateways;
    this.refusals = refusals;
    this.batchSize = batchSize;
  }

  /** Asks every question that is due; returns how many. */
  public int runOnce() {
    List<Due> due = claim();
    for (Due d : due) {
      try (TraceSpan span =
              TraceSpan.resume(d.traceparent(), "refusal follow-up").tag("gateway", d.gateway());
          LogContext ignored = LogContext.forAttempt(d.paymentId(), d.attemptId())) {
        ask(d);
      } catch (RuntimeException e) {
        log.warn("follow-up failed for attempt {}; asked again later", d.attemptId(), e);
      }
    }
    return due.size();
  }

  private List<Due> claim() {
    return tx.execute(st ->
        jdbc.query(
            "UPDATE gateway_refusals r SET next_check_at = now() + make_interval(secs => ?)"
                + " FROM payment_attempts a WHERE a.id = r.attempt_id AND r.attempt_id IN"
                + " (SELECT attempt_id FROM gateway_refusals WHERE next_check_at <= now()"
                + "   ORDER BY next_check_at LIMIT ? FOR UPDATE SKIP LOCKED)"
                + " RETURNING r.attempt_id, a.payment_id, r.gateway, a.traceparent",
            (rs, i) ->
                new Due(
                    rs.getObject("attempt_id", UUID.class),
                    rs.getObject("payment_id", UUID.class),
                    rs.getString("gateway"),
                    rs.getString("traceparent")),
            AGAIN.toSeconds(),
            batchSize));
  }

  private void ask(Due d) {
    StatusReport report = gateways.get(d.gateway()).status(d.attemptId());
    switch (report.answer()) {
      case SUCCEEDED ->
          applier.applyAttemptOutcome(
              d.attemptId(),
              new OutcomeReport(
                  AttemptOutcome.SUCCEEDED,
                  report.gatewayRef(),
                  report.feeMinor(),
                  null,
                  "follow_up"));
      case FAILED, NOT_FOUND, DECLINED -> refusals.stillNo(d.attemptId());
      case PENDING, UNAVAILABLE -> {} // no answer: the claim brings the question back
    }
  }
}
