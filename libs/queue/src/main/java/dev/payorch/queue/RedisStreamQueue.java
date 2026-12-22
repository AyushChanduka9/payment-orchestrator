package dev.payorch.queue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * Redis Streams with one consumer group per topic. For local development and tests; SQS replaces it
 * in the cloud. Redis remembers which consumer has which message and since when, which is what
 * makes redelivery after a crash possible. The dead-letter queue is a second stream, {@code
 * topic.dead}.
 */
public class RedisStreamQueue implements Queue {
  private static final String GROUP = "payorch";

  private final StringRedisTemplate redis;
  private final StreamOperations<String, String, String> streams;
  private final Consumer me = Consumer.from(GROUP, UUID.randomUUID().toString());
  private final Set<String> ready = ConcurrentHashMap.newKeySet();

  public RedisStreamQueue(StringRedisTemplate redis) {
    this.redis = redis;
    this.streams = redis.opsForStream();
  }

  @Override
  public void publish(String topic, Map<String, String> message) {
    streams.add(StreamRecords.string(message).withStreamKey(topic));
  }

  @Override
  public List<Received> receive(String topic, int max, Duration redeliverAfter) {
    try {
      return take(topic, max, redeliverAfter);
    } catch (RedisSystemException e) {
      if (!String.valueOf(e.getMessage()).contains("NOGROUP")
          && !String.valueOf(e.getCause()).contains("NOGROUP")) throw e;
      ready.remove(topic); // Redis was restarted or emptied: make the group again
      return take(topic, max, redeliverAfter);
    }
  }

  private List<Received> take(String topic, int max, Duration redeliverAfter) {
    if (ready.add(topic)) createGroup(topic);
    List<MapRecord<String, String, String>> records =
        new ArrayList<>(abandoned(topic, max, redeliverAfter));
    if (records.size() < max) {
      List<MapRecord<String, String, String>> fresh =
          streams.read(
              me,
              StreamReadOptions.empty().count(max - records.size()),
              StreamOffset.create(topic, ReadOffset.lastConsumed()));
      if (fresh != null) records.addAll(fresh);
    }
    return records.stream().map(r -> new Received(r.getId().getValue(), r.getValue())).toList();
  }

  /** Messages somebody took and never acknowledged. */
  private List<MapRecord<String, String, String>> abandoned(
      String topic, int max, Duration redeliverAfter) {
    List<RecordId> again = new ArrayList<>();
    for (PendingMessage p : streams.pending(topic, GROUP, Range.unbounded(), max)) {
      if (p.getElapsedTimeSinceLastDelivery().compareTo(redeliverAfter) < 0) continue;
      if (p.getTotalDeliveryCount() >= MAX_DELIVERIES) setAside(topic, p.getId());
      else again.add(p.getId());
    }
    // If another consumer claims one first, its idle time is reset and we simply do not get it.
    return again.isEmpty()
        ? List.of()
        : streams.claim(topic, GROUP, me.getName(), redeliverAfter, again.toArray(RecordId[]::new));
  }

  private void setAside(String topic, RecordId id) {
    var found = streams.range(topic, Range.closed(id.getValue(), id.getValue()));
    if (found != null && !found.isEmpty()) {
      Map<String, String> body = new LinkedHashMap<>(found.get(0).getValue());
      streams.add(StreamRecords.string(body).withStreamKey(topic + ".dead"));
    }
    streams.acknowledge(topic, GROUP, id);
  }

  @Override
  public void ack(String topic, Received message) {
    streams.acknowledge(topic, GROUP, RecordId.of(message.handle()));
  }

  private void createGroup(String topic) {
    try {
      redis.execute(
          (org.springframework.data.redis.core.RedisCallback<Object>)
              c ->
                  c.streamCommands()
                      .xGroupCreate(
                          topic.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                          GROUP,
                          ReadOffset.from("0"),
                          true));
    } catch (RedisSystemException e) {
      if (!String.valueOf(e.getCause()).contains("BUSYGROUP")) throw e; // it already exists
    }
  }
}
