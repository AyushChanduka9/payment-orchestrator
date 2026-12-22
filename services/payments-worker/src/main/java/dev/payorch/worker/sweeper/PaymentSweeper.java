package dev.payorch.worker.sweeper;

import dev.payorch.engine.PaymentDriver;
import dev.payorch.observability.LogContext;
import dev.payorch.observability.TraceSpan;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Finds payments that stopped moving (their process died mid-flight) and continues them. A payment
 * in {@code created} or {@code routing} is simply driven on; one in {@code attempt_pending} had a
 * gateway call in flight when its process died, so it is parked as unknown for the resolver, never
 * re-sent (see {@link PaymentDriver}).
 *
 * <p>A payment is claimed by touching its {@code updated_at}; a second sweeper finds it fresh and
 * leaves it alone.
 */
public class PaymentSweeper {
  private static final Logger log = LoggerFactory.getLogger(PaymentSweeper.class);
  private static final String IN_FLIGHT = "state IN ('created', 'routing', 'attempt_pending')";

  private final JdbcTemplate jdbc;
  private final PaymentDriver driver;
  private final double graceSeconds;
  private final int batchSize;
  private final long budgetMs;

  public PaymentSweeper(
      JdbcTemplate jdbc, PaymentDriver driver, Duration grace, int batchSize, Duration budget) {
    this.jdbc = jdbc;
    this.driver = driver;
    this.graceSeconds = grace.toMillis() / 1000.0;
    this.batchSize = batchSize;
    this.budgetMs = budget.toMillis();
  }

  /** Continues payments that stopped moving; returns how many it picked up. */
  public int runOnce() {
    List<UUID> stale =
        jdbc.queryForList(
            "SELECT id FROM payments WHERE "
                + IN_FLIGHT
                + " AND updated_at < now() - make_interval(secs => ?) ORDER BY updated_at LIMIT ?",
            UUID.class,
            graceSeconds,
            batchSize);
    int picked = 0;
    for (UUID id : stale) {
      int claimed =
          jdbc.update(
              "UPDATE payments SET updated_at = now() WHERE id = ? AND "
                  + IN_FLIGHT
                  + " AND updated_at < now() - make_interval(secs => ?)",
              id,
              graceSeconds);
      if (claimed != 1) continue; // another sweeper (or the request itself) got there first
      picked++;
      try (TraceSpan span = TraceSpan.resume(traceparent(id), "sweeper recovery");
          LogContext ignored = LogContext.forPayment(id)) {
        log.warn("sweeper continuing stalled payment {}", id);
        driver.recover(id, budgetMs);
      } catch (RuntimeException e) {
        log.warn("sweeper could not continue payment {}; will retry later", id, e);
      }
    }
    return picked;
  }

  /** The trace of whatever last happened to the payment. It may have no attempt yet. */
  private String traceparent(UUID paymentId) {
    return jdbc.query(
        "SELECT COALESCE((SELECT traceparent FROM payment_attempts WHERE payment_id = ?"
            + " ORDER BY attempt_no DESC LIMIT 1), traceparent) FROM payments WHERE id = ?",
        rs -> rs.next() ? rs.getString(1) : null,
        paymentId,
        paymentId);
  }
}
