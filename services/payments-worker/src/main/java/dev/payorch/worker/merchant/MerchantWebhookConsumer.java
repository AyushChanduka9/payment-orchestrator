package dev.payorch.worker.merchant;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.payorch.queue.Queue;
import dev.payorch.queue.Queue.Received;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Turns events from the queue into webhooks to send. It only stores them: a merchant that is down
 * for an hour must not hold up the queue, so sending and retrying is {@link
 * MerchantWebhookSender}'s job.
 *
 * <p>Store first, acknowledge second. A crash in between means the queue delivers the event again,
 * and then the primary key drops the copy.
 */
public class MerchantWebhookConsumer {
  private static final Logger log = LoggerFactory.getLogger(MerchantWebhookConsumer.class);
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final int BATCH = 50;
  private static final Duration REDELIVER_AFTER = Duration.ofSeconds(30);

  private final JdbcTemplate jdbc;
  private final Queue queue;
  private final String topic;

  public MerchantWebhookConsumer(JdbcTemplate jdbc, Queue queue, String topic) {
    this.jdbc = jdbc;
    this.queue = queue;
    this.topic = topic;
  }

  /** Handles one batch; returns how many events it took from the queue. */
  public int runOnce() {
    List<Received> messages = queue.receive(topic, BATCH, REDELIVER_AFTER);
    for (Received m : messages) {
      try {
        store(m);
        queue.ack(topic, m);
      } catch (RuntimeException e) {
        // Not acknowledged: the queue tries again, and in the end sets it aside.
        log.warn("could not store event {}", m.body().get("event_id"), e);
      }
    }
    return messages.size();
  }

  private void store(Received m) {
    UUID event = UUID.fromString(field(m, "event_id"));
    UUID payment = UUID.fromString(field(m, "aggregate_id"));
    String type = field(m, "type");
    int stored =
        jdbc.update(
            "INSERT INTO merchant_webhooks (event_id, merchant_id, payment_id, event_type, body)"
                + " SELECT ?, m.id, p.id, ?, ? FROM payments p JOIN merchants m ON m.id = p.merchant_id"
                + " WHERE p.id = ? AND m.webhook_url IS NOT NULL ON CONFLICT (event_id) DO NOTHING",
            event,
            type,
            body(event, type, field(m, "payload")),
            payment);
    if (stored == 0 && !exists(payment)) {
      throw new IllegalStateException("there is no payment " + payment);
    }
  }

  private boolean exists(UUID payment) {
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            "SELECT EXISTS (SELECT FROM payments WHERE id = ?)", Boolean.class, payment));
  }

  private static String body(UUID event, String type, String payload) {
    try {
      JsonNode data = JSON.readTree(payload);
      ObjectNode body = JSON.createObjectNode();
      body.put("id", event.toString());
      body.put("type", type);
      body.set("data", data);
      return JSON.writeValueAsString(body);
    } catch (JsonProcessingException e) {
      throw new IllegalArgumentException("unreadable payload", e);
    }
  }

  private static String field(Received m, String name) {
    String value = m.body().get(name);
    if (value == null) throw new IllegalArgumentException("message without " + name);
    return value;
  }
}
