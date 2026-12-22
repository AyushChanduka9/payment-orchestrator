package dev.payorch.worker.outbox;

import dev.payorch.observability.TraceSpan;
import dev.payorch.queue.Queue;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Moves committed outbox rows onto the queue.
 *
 * <p>One batch = one transaction: lock unpublished rows with {@code FOR UPDATE SKIP LOCKED}
 * (several publishers can run at once and each gets different rows), publish each, then mark them
 * published, then commit. If the process dies after publishing but before the commit, the rows are
 * still unpublished and get sent again: delivery is AT LEAST ONCE, never "lost". Each message
 * carries the outbox row's id as {@code event_id} so consumers can drop the duplicate.
 *
 * <p>Ordering: rows are taken oldest-first, but with several publishers two events of the same
 * payment can reach the queue out of order. Consumers must therefore treat events as "something
 * changed, go look" and read current state, not rely on arrival order.
 */
public class OutboxPublisher {
  private final JdbcTemplate jdbc;
  private final TransactionTemplate tx;
  private final Queue queue;
  private final String topic;
  private final int batchSize;

  public OutboxPublisher(
      JdbcTemplate jdbc, TransactionTemplate tx, Queue queue, String topic, int batchSize) {
    this.jdbc = jdbc;
    this.tx = tx;
    this.queue = queue;
    this.topic = topic;
    this.batchSize = batchSize;
  }

  private record Row(
      String id, String aggregateId, String type, String payload, String traceparent) {}

  private void publish(Row row, Map<String, String> message) {
    if (row.traceparent() == null) {
      send(row, message);
      return;
    }
    message.put("traceparent", row.traceparent());
    try (TraceSpan span =
        TraceSpan.resume(row.traceparent(), "outbox publish").tag("event_type", row.type())) {
      send(row, message);
    }
  }

  private void send(Row row, Map<String, String> message) {
    queue.publish(topic, message);
    jdbc.update("UPDATE outbox_events SET published_at = now() WHERE id = ?::uuid", row.id());
  }

  /** Publishes one batch; returns how many events it handled. */
  public int publishBatch() {
    Integer handled =
        tx.execute(st -> {
          List<Row> rows =
              jdbc.query(
                  "SELECT id, aggregate_id, event_type, payload::text AS payload, traceparent"
                      + " FROM outbox_events"
                      + " WHERE published_at IS NULL ORDER BY id LIMIT ? FOR UPDATE SKIP LOCKED",
                  (rs, i) ->
                      new Row(
                          rs.getString("id"),
                          rs.getString("aggregate_id"),
                          rs.getString("event_type"),
                          rs.getString("payload"),
                          rs.getString("traceparent")),
                  batchSize);
          for (Row row : rows) {
            Map<String, String> message = new LinkedHashMap<>();
            message.put("event_id", row.id());
            message.put("aggregate_id", row.aggregateId());
            message.put("type", row.type());
            message.put("payload", row.payload());
            publish(row, message);
          }
          return rows.size();
        });
    return handled == null ? 0 : handled;
  }
}
