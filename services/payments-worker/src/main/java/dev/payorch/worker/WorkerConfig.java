package dev.payorch.worker;

import dev.payorch.queue.Queue;
import dev.payorch.queue.RedisStreamQueue;
import dev.payorch.worker.outbox.OutboxPublisher;
import dev.payorch.worker.outbox.OutboxScheduler;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration
@EnableScheduling
class WorkerConfig {

  @Bean
  Queue queue(StringRedisTemplate redis) {
    return new RedisStreamQueue(redis);
  }

  @Bean
  OutboxPublisher outboxPublisher(
      JdbcTemplate jdbc,
      TransactionTemplate tx,
      Queue queue,
      @Value("${payorch.outbox.topic:payorch.events}") String topic,
      @Value("${payorch.outbox.batch-size:50}") int batchSize) {
    return new OutboxPublisher(jdbc, tx, queue, topic, batchSize);
  }

  @Bean
  OutboxScheduler outboxScheduler(OutboxPublisher publisher) {
    return new OutboxScheduler(publisher);
  }
}
