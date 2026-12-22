package dev.payorch.worker.outbox;

import dev.payorch.observability.TraceSpan;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/** Polls the outbox. A failed batch is simply tried again on the next tick. */
public class OutboxScheduler {
  private static final Logger log = LoggerFactory.getLogger(OutboxScheduler.class);
  private final OutboxPublisher publisher;

  public OutboxScheduler(OutboxPublisher publisher) {
    this.publisher = publisher;
  }

  @Scheduled(fixedDelayString = "${payorch.outbox.poll-interval:200ms}")
  void tick() {
    try {
      TraceSpan.unrecorded(() -> {
        while (publisher.publishBatch() > 0) {
          // keep draining until the outbox is empty
        }
      });
    } catch (RuntimeException e) {
      log.warn("outbox batch failed; will retry on the next tick", e);
    }
  }
}
