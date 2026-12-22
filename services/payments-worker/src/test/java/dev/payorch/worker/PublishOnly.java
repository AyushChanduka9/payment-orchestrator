package dev.payorch.worker;

import dev.payorch.queue.Queue;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

/** A queue for tests of the publishing side. */
record PublishOnly(BiConsumer<String, Map<String, String>> onPublish) implements Queue {
  @Override
  public void publish(String topic, Map<String, String> message) {
    onPublish.accept(topic, message);
  }

  @Override
  public List<Received> receive(String topic, int max, Duration redeliverAfter) {
    throw new UnsupportedOperationException();
  }

  @Override
  public void ack(String topic, Received message) {
    throw new UnsupportedOperationException();
  }
}
