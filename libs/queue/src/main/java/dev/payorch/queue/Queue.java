package dev.payorch.queue;

import java.util.Map;

/**
 * At-least-once publishing. Delivery can repeat, so every message carries an {@code event_id} field
 * and consumers must dedupe on it.
 */
public interface Queue {
  void publish(String topic, Map<String, String> message);
}
