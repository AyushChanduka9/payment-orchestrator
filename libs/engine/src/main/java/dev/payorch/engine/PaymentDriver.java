package dev.payorch.engine;

import dev.payorch.core.AttemptOutcome;
import dev.payorch.core.FailureAction;
import dev.payorch.core.FailureClassifier;
import dev.payorch.core.GatewayResult;
import dev.payorch.core.Money;
import dev.payorch.core.PaymentEvent;
import dev.payorch.core.PaymentState;
import dev.payorch.engine.PaymentRepository.AttemptRow;
import dev.payorch.engine.PaymentRepository.PaymentRow;
import dev.payorch.gateway.ChargeCommand;
import dev.payorch.observability.LogContext;
import dev.payorch.observability.TraceSpan;
import dev.payorch.routing.BankBuckets;
import dev.payorch.routing.GatewayHealth;
import dev.payorch.routing.Router;
import dev.payorch.routing.RoutingDecision;
import dev.payorch.routing.RoutingRequest;
import dev.payorch.routing.RoutingStats;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Moves a payment forward through routing and attempts until it is settled, parked in {@code
 * resolving}, or out of time. Used by the API (request path) and the worker (sweeper, resolver), so
 * both follow the same failover rules.
 *
 * <p>Failover rules (spec, retry and failover policy): a hard decline stops; a definite soft
 * failure fails over at once, or after the wait of the {@link RefusalBook}; an unknown outcome is
 * parked in {@code resolving} and NOT failed over (the resolver does that only after the gateway
 * confirms "not charged"); a config error takes the gateway out of rotation and fails over. No
 * database transaction is held across a gateway call.
 */
public class PaymentDriver {
  private static final Logger log = LoggerFactory.getLogger(PaymentDriver.class);

  private final TransactionTemplate tx;
  private final PaymentRepository payments;
  private final OutcomeApplier applier;
  private final Router router;
  private final GatewayClients gateways;
  private final GatewayHealth health;
  private final RoutingStats stats;
  private final EngineMetrics metrics;
  private final int maxAttempts;
  private final LongSupplier clock;

  public PaymentDriver(
      TransactionTemplate tx,
      PaymentRepository payments,
      OutcomeApplier applier,
      Router router,
      GatewayClients gateways,
      GatewayHealth health,
      RoutingStats stats,
      EngineMetrics metrics,
      int maxAttempts,
      LongSupplier clock) {
    this.tx = tx;
    this.payments = payments;
    this.applier = applier;
    this.router = router;
    this.gateways = gateways;
    this.health = health;
    this.stats = stats;
    this.metrics = metrics;
    this.maxAttempts = maxAttempts;
    this.clock = clock;
  }

  /**
   * {@link #drive} for a payment whose previous process is known to be dead (sweeper grace period
   * or idempotency lease expired). If a gateway call was in flight, nobody will ever report on it,
   * and we do not know whether it charged. So it is parked as unknown, never sent again.
   */
  public void recover(UUID paymentId, long budgetMs) {
    if (payments.find(paymentId).orElseThrow().state() == PaymentState.ATTEMPT_PENDING) {
      payments
          .activeAttempt(paymentId)
          .ifPresent(a ->
              applier.applyAttemptOutcome(a, OutcomeReport.of(AttemptOutcome.UNKNOWN, "recovery")));
    }
    drive(paymentId, budgetMs);
  }

  /**
   * Safe to call from several threads at once (request, webhook, worker): one starts the next
   * attempt, the others return.
   *
   * @param budgetMs no NEW attempt is started after this long; each call is still bounded by its
   *     own read timeout. The payment is left in {@code routing} for the worker's sweeper to
   *     continue.
   */
  public void drive(UUID paymentId, long budgetMs) {
    long startedAt = clock.getAsLong();
    for (int step = 0; step < 12; step++) {
      PaymentRow p = payments.find(paymentId).orElseThrow();
      switch (p.state()) {
        case CREATED ->
            tx.executeWithoutResult(s -> payments.transition(p, PaymentEvent.ACCEPTED, null));
        case ROUTING -> {
          boolean overBudget =
              clock.getAsLong() - startedAt > budgetMs && !payments.attempts(paymentId).isEmpty();
          if (overBudget) {
            log.info(
                "request budget used up; leaving payment {} in routing for the worker", paymentId);
            return;
          }
          if (!route(p)) return; // someone else is driving this payment
        }
        default -> {
          // attempt_pending: another thread is waiting on the gateway and will report the outcome.
          // resolving, captured, failed, needs_review, refunded: nothing to drive.
          return;
        }
      }
    }
    throw new IllegalStateException("payment did not settle in 12 steps: " + paymentId);
  }

  /** Returns false if another thread started the next attempt first. */
  private boolean route(PaymentRow p) {
    List<AttemptRow> before = payments.attempts(p.id());
    int attemptsSoFar = before.size();
    RoutingDecision decision = attemptsSoFar >= maxAttempts ? null : decide(p);
    if (decision == null || decision.gateway().isEmpty()) {
      if (decision != null)
        log.warn("no eligible gateway for {}: {}", p.id(), decision.candidates());
      tx.executeWithoutResult(
          s -> payments.transition(p, PaymentEvent.NO_GATEWAY_LEFT, "no_gateway_available"));
      return true;
    }
    UUID attemptId;
    try {
      attemptId = tx.execute(s -> payments.startAttempt(p, decision));
    } catch (DuplicateKeyException | PaymentRepository.LostRace e) {
      log.info("another thread started the next attempt of payment {} first", p.id());
      return false;
    }
    String gateway = decision.chosen();
    if (!before.isEmpty()) {
      AttemptRow last = before.get(before.size() - 1);
      metrics.failover(
          last.gateway(), gateway, last.wasUnknown() ? "confirmed_not_charged" : "soft_failure");
    }
    try (TraceSpan span = TraceSpan.start("gateway attempt").tag("gateway", gateway);
        LogContext ignored = LogContext.forAttempt(p.id(), attemptId)) {
      long calledAt = System.nanoTime();
      GatewayResult result =
          gateways
              .get(gateway)
              .charge(
                  new ChargeCommand(
                      attemptId,
                      Money.of(p.amountMinor(), p.currency()),
                      p.method(),
                      p.instrument(),
                      p.customerRef()));
      metrics.attemptLatency(gateway, p.method(), Duration.ofNanos(System.nanoTime() - calledAt));
      span.tag("result", result.getClass().getSimpleName().toLowerCase(java.util.Locale.ROOT));
      FailureAction action = FailureClassifier.classify(result);
      health.record(gateway, p.method(), isGatewayFault(result));
      if (!(result instanceof GatewayResult.Declined)) {
        // A hard decline is the customer's problem, so routing must not learn from it.
        stats.record(
            gateway,
            p.method(),
            BankBuckets.of(p.method(), p.instrument()),
            !isGatewayFault(result));
      }
      if (action == FailureAction.FAILOVER_AND_DISABLE) {
        log.error(
            "gateway {} rejected {} as a config error ({}); taking it out of rotation",
            gateway,
            p.method(),
            result);
        health.trip(gateway, p.method());
      }
      applier.applyAttemptOutcome(attemptId, report(result));
    }
    return true;
  }

  private RoutingDecision decide(PaymentRow p) {
    try (TraceSpan span = TraceSpan.start("routing decision").payment(p.id())) {
      RoutingDecision d =
          router.decide(
              new RoutingRequest(
                  p.method(),
                  p.currency(),
                  p.amountMinor(),
                  p.instrument(),
                  payments.triedGateways(p.id())));
      span.tag("strategy", d.strategy().db())
          .tag("gateway", d.gateway().orElse("none"))
          .tag("reason", d.reason())
          .tag("exploration", String.valueOf(d.exploration()));
      return d;
    }
  }

  private static boolean isGatewayFault(GatewayResult r) {
    return r instanceof GatewayResult.Unknown || r instanceof GatewayResult.Failed;
  }

  public static OutcomeReport report(GatewayResult r) {
    return switch (r) {
      case GatewayResult.Success s ->
          new OutcomeReport(AttemptOutcome.SUCCEEDED, s.gatewayRef(), s.feeMinor(), null, "api");
      case GatewayResult.Declined d ->
          new OutcomeReport(AttemptOutcome.DECLINED, null, null, d.code(), "api");
      case GatewayResult.Failed f ->
          new OutcomeReport(
              AttemptOutcome.FAILED,
              null,
              null,
              f.code(),
              "api",
              f.kind() == GatewayResult.Failed.Kind.CONFIG
                  ? OutcomeReport.Refusal.NOT_ACCEPTED
                  : OutcomeReport.Refusal.REFUSED);
      case GatewayResult.Unknown u ->
          new OutcomeReport(AttemptOutcome.UNKNOWN, null, null, u.reason(), "api");
    };
  }
}
