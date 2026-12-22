package dev.payorch.engine;

import dev.payorch.core.PaymentState;
import dev.payorch.core.UuidV7Generator;
import dev.payorch.observability.TraceSpan;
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
        "INSERT INTO outbox_events (id, aggregate_id, event_type, payload, traceparent, created_at)"
            + " VALUES (?, ?, ?, ?::jsonb, ?, now())",
        UuidV7Generator.generate(),
        paymentId,
        type,
        payloadJson,
        TraceSpan.currentTraceparent());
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
          case REFUNDED -> "payment.refunded";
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
