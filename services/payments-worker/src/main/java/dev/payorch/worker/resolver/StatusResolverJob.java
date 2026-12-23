package dev.payorch.worker.resolver;

import dev.payorch.core.AttemptOutcome;
import dev.payorch.core.Backoff;
import dev.payorch.core.PaymentEvent;
import dev.payorch.core.PaymentState;
import dev.payorch.core.ResolverDecision;
import dev.payorch.core.StatusAnswer;
import dev.payorch.core.StatusReport;
import dev.payorch.core.StatusResolver;
import dev.payorch.engine.ApplyResult;
import dev.payorch.engine.GatewayClients;
import dev.payorch.engine.OutcomeApplier;
import dev.payorch.engine.OutcomeReport;
import dev.payorch.engine.PaymentDriver;
import dev.payorch.engine.PaymentRepository;
import dev.payorch.observability.LogContext;
import dev.payorch.observability.TraceSpan;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.random.RandomGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Finds out what really happened to attempts whose outcome is unknown.
 *
 * <p>Each due attempt: ask the gateway's status API, let the pure {@link StatusResolver} judge the
 * answer, and either apply a conclusive outcome through the shared gate, schedule another check
 * (exponential backoff, full jitter), or, past the deadline, park the payment for a human.
 *
 * <p>The rule that matters: only a confirmed failure (or a believable 404) lets the payment fail
 * over. A pending charge, an erroring status API or a timeout never does.
 *
 * <p>A check is CLAIMED first (its next-check time is pushed out by a lease, in a short transaction
 * with {@code SKIP LOCKED}), and the slow gateway call happens afterwards with no transaction open.
 * If this worker dies mid-check the lease expires and another worker retries.
 */
public class StatusResolverJob {
  private static final Logger log = LoggerFactory.getLogger(StatusResolverJob.class);

  private record Due(
      UUID attemptId,
      UUID paymentId,
      String gateway,
      int checkCount,
      long ageMs,
      boolean pastDeadline,
      boolean parked,
      String traceparent) {}

  private final JdbcTemplate jdbc;
  private final TransactionTemplate tx;
  private final OutcomeApplier applier;
  private final PaymentDriver driver;
  private final GatewayClients gateways;
  private final ResolverConfig config;
  private final RandomGenerator random;
  private final PaymentRepository payments;

  public StatusResolverJob(
      JdbcTemplate jdbc,
      TransactionTemplate tx,
      PaymentRepository payments,
      OutcomeApplier applier,
      PaymentDriver driver,
      GatewayClients gateways,
      ResolverConfig config,
      RandomGenerator random) {
    this.jdbc = jdbc;
    this.tx = tx;
    this.applier = applier;
    this.driver = driver;
    this.gateways = gateways;
    this.config = config;
    this.random = random;
    this.payments = payments;
  }

  /** Checks every attempt whose check is due; returns how many it checked. */
  public int runOnce() {
    List<Due> due = claim();
    if (due.size() == 1) {
      checkSafely(due.get(0));
      return 1;
    }
    // At once, not one after the other: a check that ends in a failover includes a whole charge at
    // the next gateway, and the other payments (and their customers) must not wait for that.
    List<Future<?>> running = new ArrayList<>();
    try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
      for (Due d : due) running.add(threads.submit(() -> checkSafely(d)));
    }
    for (Future<?> f : running) {
      if (f.state() == Future.State.FAILED && f.exceptionNow() instanceof Error e) throw e;
    }
    return due.size();
  }

  private void checkSafely(Due d) {
    try (TraceSpan span =
            TraceSpan.resume(d.traceparent(), "status check").tag("gateway", d.gateway());
        LogContext ignored = LogContext.forAttempt(d.paymentId(), d.attemptId())) {
      check(d);
    } catch (RuntimeException e) {
      log.warn(
          "status check failed for attempt {}; the claim lease will retry it", d.attemptId(), e);
    }
  }

  private List<Due> claim() {
    return tx.execute(st -> {
      List<Due> rows =
          jdbc.query(
              "SELECT a.id, a.payment_id, a.gateway, a.check_count, a.traceparent, p.state,"
                  + " (extract(epoch FROM (now() - a.created_at)) * 1000)::bigint AS age_ms,"
                  + " (p.resolve_deadline IS NOT NULL AND p.resolve_deadline <= now()) AS past"
                  + " FROM payment_attempts a JOIN payments p ON p.id = a.payment_id"
                  + " WHERE a.state = 'unknown' AND a.next_check_at <= now()"
                  + " AND p.state IN ('resolving', 'needs_review')"
                  + " ORDER BY a.next_check_at LIMIT ? FOR UPDATE OF a SKIP LOCKED",
              (rs, i) ->
                  new Due(
                      rs.getObject("id", UUID.class),
                      rs.getObject("payment_id", UUID.class),
                      rs.getString("gateway"),
                      rs.getInt("check_count"),
                      rs.getLong("age_ms"),
                      rs.getBoolean("past"),
                      "needs_review".equals(rs.getString("state")),
                      rs.getString("traceparent")),
              config.batchSize());
      for (Due d : rows) {
        jdbc.update(
            "UPDATE payment_attempts SET next_check_at = now() + make_interval(secs => ?) WHERE id = ?",
            config.claimLease().toMillis() / 1000.0,
            d.attemptId());
      }
      return rows;
    });
  }

  private void check(Due d) {
    StatusReport report = gateways.get(d.gateway()).status(d.attemptId());
    ResolverDecision decision =
        StatusResolver.decide(
            report.answer(), d.ageMs(), config.minNotFoundAge().toMillis(), d.pastDeadline());
    switch (decision) {
      case ResolverDecision.Resolved r -> {
        if (d.parked() && r.outcome() != AttemptOutcome.SUCCEEDED) {
          // A parked payment is never failed over automatically; only proof of a charge moves it.
          reschedule(d, config.needsReviewRecheck().toMillis());
          return;
        }
        ApplyResult applied =
            applier.applyAttemptOutcome(
                d.attemptId(),
                new OutcomeReport(
                    r.outcome(),
                    report.gatewayRef(),
                    report.feeMinor(),
                    null,
                    "resolver",
                    refusal(report.answer())));
        log.info(
            "attempt {} resolved as {} via status API: {}",
            d.attemptId(),
            r.outcome(),
            applied.kind());
        if (applied.paymentState() == PaymentState.ROUTING) {
          // Confirmed not charged: only now may the payment fail over.
          driver.drive(d.paymentId(), config.driveBudget().toMillis());
        }
      }
      case ResolverDecision.StillUnknown s ->
          reschedule(
              d,
              Backoff.delayMs(
                  d.checkCount(),
                  config.backoffBase().toMillis(),
                  config.backoffCap().toMillis(),
                  random));
      case ResolverDecision.DeadlineExceeded x -> {
        if (d.parked()) {
          reschedule(d, config.needsReviewRecheck().toMillis());
        } else {
          park(d);
        }
      }
    }
  }

  private static OutcomeReport.Refusal refusal(StatusAnswer answer) {
    return switch (answer) {
      case FAILED -> OutcomeReport.Refusal.REFUSED;
      case NOT_FOUND -> OutcomeReport.Refusal.NOT_FOUND;
      default -> null;
    };
  }

  private void reschedule(Due d, long delayMs) {
    jdbc.update(
        "UPDATE payment_attempts SET next_check_at = now() + make_interval(secs => ?),"
            + " check_count = check_count + 1 WHERE id = ? AND state = 'unknown'",
        delayMs / 1000.0,
        d.attemptId());
  }

  /** Past the deadline and still not conclusive: a human must look. NEVER fail over from here. */
  private void park(Due d) {
    tx.executeWithoutResult(st ->
        payments
            .find(d.paymentId())
            .filter(p -> p.state() == PaymentState.RESOLVING)
            .ifPresent(p -> {
              if (payments.transition(p, PaymentEvent.RESOLUTION_DEADLINE, null)) {
                log.error(
                    "payment {} unresolved past its deadline; parked as needs_review",
                    d.paymentId());
              }
            }));
    reschedule(d, config.needsReviewRecheck().toMillis());
  }
}
