package dev.payorch.api.payment;

import dev.payorch.core.PaymentState;
import dev.payorch.core.UuidV7Generator;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Writes outbox events. Always called INSIDE the transaction that changes the state, which is the
 * whole point of the outbox: the event exists if and only if the change committed.
 */
public final class OutboxWriter {
  private OutboxWriter() {}

  public static void write(JdbcTemplate jdbc, UUID paymentId, String type, String payloadJson) {
    jdbc.update(
        "INSERT INTO outbox_events (id, aggregate_id, event_type, payload, created_at)"
            + " VALUES (?, ?, ?, ?::jsonb, ?)",
        UuidV7Generator.generate(),
        paymentId,
        type,
        payloadJson,
        Timestamp.from(Instant.now()));
  }

  /** Emits the event for a payment that just entered {@code state}, if that state has one. */
  public static void writeForState(
      JdbcTemplate jdbc, UUID paymentId, UUID attemptId, PaymentState state) {
    String type =
        switch (state) {
          case CAPTURED -> "payment.captured";
          case FAILED -> "payment.failed";
          case RESOLVING -> "payment.resolving";
          case NEEDS_REVIEW -> "payment.needs_review";
          default -> null; // routing / attempt_pending are internal steps
        };
    if (type != null) {
      write(
          jdbc,
          paymentId,
          type,
          "{\"payment_id\":\""
              + paymentId
              + "\",\"attempt_id\":\""
              + attemptId
              + "\",\"state\":\""
              + state.db()
              + "\"}");
    }
  }
}
