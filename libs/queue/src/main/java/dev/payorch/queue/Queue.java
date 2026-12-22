package dev.payorch.queue;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * At-least-once messaging with one dead-letter queue. A message can arrive more than once, so every
 * message carries an {@code event_id} field and consumers must dedupe on it.
 */
public interface Queue {
  /** How often a message is handed out before it is set aside in the dead-letter queue. */
  int MAX_DELIVERIES = 5;

  void publish(String topic, Map<String, String> message);

  /**
   * Takes up to {@code max} messages. Whatever is not acknowledged within {@code redeliverAfter}
   * (the consumer crashed, or could not handle it) is handed out again.
   */
  List<Received> receive(String topic, int max, Duration redeliverAfter);

  /** Done with it, for good. */
  void ack(String topic, Received message);

  /**
   * @param handle what the queue needs to acknowledge it; meaningless to the consumer
   */
  record Received(String handle, Map<String, String> body) {}
}
