package dev.payorch.queue;

import java.util.Map;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * Publishes to a Redis Stream (XADD). Local development and tests; SQS replaces it in the cloud.
 */
public class RedisStreamQueue implements Queue {
  private final StringRedisTemplate redis;

  public RedisStreamQueue(StringRedisTemplate redis) {
    this.redis = redis;
  }

  @Override
  public void publish(String topic, Map<String, String> message) {
    redis.opsForStream().add(StreamRecords.string(message).withStreamKey(topic));
  }
}
