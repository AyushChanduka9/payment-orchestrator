package dev.payorch.engine;

import dev.payorch.core.AttemptState;
import dev.payorch.core.PaymentMethod;
import dev.payorch.core.PaymentState;
import dev.payorch.routing.BankBuckets;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import java.time.Duration;
import java.util.stream.DoubleStream;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The business metrics of the engine.
 *
 * <p>Everything that describes money or state is counted AFTER the surrounding transaction commits.
 * An outcome can be applied inside a larger transaction (webhooks do that), so "the method
 * returned" does not mean "it happened": a rollback must leave the counters untouched.
 *
 * <p>Labels are always from a small fixed set. A payment id or a raw bank code would create a new
 * time series per payment; those belong in logs and traces.
 */
public final class EngineMetrics {
  /** Records nothing; for code that only reads. */
  public static final EngineMetrics NONE = new EngineMetrics(new CompositeMeterRegistry());

  private static final Duration[] CALL_BUCKETS =
      seconds(0.05, 0.1, 0.2, 0.3, 0.5, 0.75, 1, 1.5, 2, 3, 5);
  private static final Duration[] UNKNOWN_BUCKETS = seconds(0.5, 1, 2, 5, 10, 20, 30, 60, 300);

  private final MeterRegistry registry;

  public EngineMetrics(MeterRegistry registry) {
    this.registry = registry;
  }

  /** A payment settled, or was parked for a human (it may still be captured later). */
  void paymentReached(PaymentState state, PaymentMethod method) {
    switch (state) {
      case CAPTURED, FAILED, NEEDS_REVIEW ->
          count("payments", "state", state.db(), "method", method.db());
      default -> {} // on the way, or refunded (which is not a payment outcome)
    }
  }

  /**
   * The FIRST answer to an attempt, so every attempt counts exactly once. What an {@code unknown}
   * later turned out to be is in {@link #unknownResolved}.
   */
  void attemptAnswered(
      String gateway, PaymentMethod method, String instrument, AttemptState outcome) {
    count(
        "attempts",
        "gateway",
        gateway,
        "method",
        method.db(),
        "bank",
        BankBuckets.of(method, instrument),
        "outcome",
        outcome.db());
  }

  void unknownResolved(String gateway, String source, AttemptState outcome, Duration unknownFor) {
    Timer timer =
        histogram("unknown.resolution", UNKNOWN_BUCKETS)
            .description("From losing track of a charge to knowing what happened")
            .tag("gateway", gateway)
            .tag("resolved_by", "resolver".equals(source) ? "poll" : source)
            .tag("outcome", outcome.db())
            .register(registry);
    afterCommit(() -> timer.record(unknownFor));
  }

  /** A capture and its fee. Cost per success = fees / captures, divided in the query. */
  void captured(String strategy, String gateway, String currency, long feeMinor) {
    String[] tags = {
      "strategy", strategy == null ? "none" : strategy, "gateway", gateway, "currency", currency
    };
    count("payment.captures", tags);
    count("payment.fees.minor", feeMinor, tags);
  }

  /**
   * A charge on an attempt we had recorded as not charged; {@code second}: a real double charge.
   */
  void unexpectedCharge(String gateway, boolean second) {
    count(second ? "double.charges.detected" : "late.successes.detected", "gateway", gateway);
  }

  void failoverWait(String gateway, int seconds) {
    count("failover.waits", "gateway", gateway, "seconds", String.valueOf(seconds));
  }

  /** A gateway charged after saying that it had not; {@code tooLate}: we had believed it. */
  void refusalTakenBack(String gateway, boolean tooLate) {
    count("refusals.taken.back", "gateway", gateway, "seen", tooLate ? "too_late" : "in_time");
  }

  void failover(String from, String to, String reason) {
    count("failovers", "from", from, "to", to, "reason", reason);
  }

  void attemptLatency(String gateway, PaymentMethod method, Duration took) {
    histogram("attempt.latency", CALL_BUCKETS)
        .description("One charge call to a gateway, timeouts included")
        .tag("gateway", gateway)
        .tag("method", method.db())
        .register(registry)
        .record(took);
  }

  private static Timer.Builder histogram(String name, Duration... buckets) {
    return Timer.builder(name).serviceLevelObjectives(buckets);
  }

  private static Duration[] seconds(double... values) {
    return DoubleStream.of(values)
        .mapToObj(v -> Duration.ofMillis(Math.round(v * 1000)))
        .toArray(Duration[]::new);
  }

  private void count(String name, String... tags) {
    count(name, 1, tags);
  }

  private void count(String name, double amount, String... tags) {
    afterCommit(() -> registry.counter(name, tags).increment(amount));
  }

  /** Now if there is no transaction, otherwise once the OUTERMOST one has committed. */
  private static void afterCommit(Runnable record) {
    if (!TransactionSynchronizationManager.isSynchronizationActive()) {
      record.run();
      return;
    }
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            record.run();
          }
        });
  }
}
