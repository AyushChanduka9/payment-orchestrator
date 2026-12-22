package dev.payorch.queue;

import static org.assertj.core.api.Assertions.assertThat;

import dev.payorch.queue.Queue.Received;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

/**
 * The same promises, kept by both implementations. SQS itself needs an AWS account, so ElasticMQ, a
 * server that speaks the SQS protocol, stands in for it.
 */
class QueueContractIT {
  static final Duration SOON = Duration.ofSeconds(1);
  static final Duration LATER = Duration.ofSeconds(60);

  abstract static class Contract {
    Queue queue;
    String topic;

    abstract int deadLetters();

    static Map<String, String> event(String id) {
      return Map.of("event_id", id, "type", "payment.captured");
    }

    /** SQS may answer with fewer messages than there are, so ask until enough have come. */
    List<Received> receive(int expected, Duration redeliverAfter) throws InterruptedException {
      List<Received> all = new ArrayList<>();
      for (int i = 0; i < 40 && all.size() < expected; i++) {
        all.addAll(queue.receive(topic, 10, redeliverAfter));
        if (all.size() < expected) Thread.sleep(100);
      }
      return all;
    }

    static List<String> ids(List<Received> messages) {
      return messages.stream().map(m -> m.body().get("event_id")).toList();
    }

    @Test
    void whatIsPublishedArrivesWithAllItsFields() throws Exception {
      queue.publish(topic, event("a"));
      assertThat(receive(1, LATER))
          .singleElement()
          .extracting(Received::body)
          .isEqualTo(event("a"));
    }

    @Test
    void anAcknowledgedMessageNeverComesBack() throws Exception {
      queue.publish(topic, event("a"));
      queue.ack(topic, receive(1, SOON).get(0));
      Thread.sleep(1_500);
      assertThat(queue.receive(topic, 10, SOON)).isEmpty();
    }

    @Test
    void ifTheConsumerDiesTheMessageIsHandedOutAgain_butNotBeforeItsTime() throws Exception {
      queue.publish(topic, event("a"));
      Duration wait = Duration.ofSeconds(4); // longer than one receive() may take
      assertThat(ids(receive(1, wait))).containsExactly("a"); // and then this consumer is gone
      assertThat(queue.receive(topic, 10, wait)).isEmpty();
      Thread.sleep(4_000);
      assertThat(ids(receive(1, wait))).containsExactly("a");
    }

    @Test
    void aMessageNobodyCanHandleIsSetAside_andDoesNotBlockTheOthers() throws Exception {
      queue.publish(topic, event("poison"));
      for (int i = 0; i < Queue.MAX_DELIVERIES; i++) {
        assertThat(ids(receive(1, SOON))).as("delivery %s", i + 1).containsExactly("poison");
        Thread.sleep(1_100);
      }
      queue.publish(topic, event("good"));
      assertThat(ids(receive(1, SOON))).containsExactly("good");
      assertThat(deadLetters()).isEqualTo(1);
    }

    @Test
    void twoConsumersShareTheWork() throws Exception {
      int n = 60;
      for (int i = 0; i < n; i++) queue.publish(topic, event("e" + i));
      Set<String> seen = ConcurrentHashMap.newKeySet();
      List<String> all = java.util.Collections.synchronizedList(new ArrayList<>());
      try (var pool = Executors.newFixedThreadPool(2)) {
        for (int t = 0; t < 2; t++) {
          Queue mine = another();
          pool.submit(() -> {
            for (int i = 0; i < 60 && seen.size() < n; i++) {
              for (Received r : mine.receive(topic, 10, LATER)) {
                seen.add(r.body().get("event_id"));
                all.add(r.body().get("event_id"));
                mine.ack(topic, r);
              }
            }
          });
        }
      }
      assertThat(seen).hasSize(n);
      assertThat(all).as("nothing was handed to both").hasSize(n);
    }

    /** Another consumer process on the same queue. */
    abstract Queue another();
  }

  @Nested
  class Redis extends Contract {
    static final GenericContainer<?> SERVER =
        new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
    static StringRedisTemplate redis;

    @BeforeEach
    void setUp() {
      if (redis == null) {
        SERVER.start();
        LettuceConnectionFactory cf =
            new LettuceConnectionFactory(
                new RedisStandaloneConfiguration(SERVER.getHost(), SERVER.getMappedPort(6379)));
        cf.afterPropertiesSet();
        redis = new StringRedisTemplate(cf);
      }
      topic = "t-" + UUID.randomUUID();
      queue = another();
    }

    @Override
    Queue another() {
      return new RedisStreamQueue(redis);
    }

    @Override
    int deadLetters() {
      return redis.opsForStream().size(topic + ".dead").intValue();
    }

    @Test
    void aRedisThatForgotEverythingDoesNotStopTheConsumer() throws Exception {
      queue.publish(topic, event("a"));
      assertThat(receive(1, LATER)).hasSize(1);
      redis.delete(topic);
      queue.publish(topic, event("b"));
      assertThat(ids(receive(1, LATER))).containsExactly("b");
    }
  }

  @Nested
  class Sqs extends Contract {
    static final GenericContainer<?> SERVER =
        new GenericContainer<>("softwaremill/elasticmq-native:1.7.1").withExposedPorts(9324);
    static SqsClient sqs;
    String url;
    String dead;

    @BeforeEach
    void setUp() {
      if (sqs == null) {
        SERVER.start();
        sqs =
            SqsClient.builder()
                .httpClient(UrlConnectionHttpClient.create())
                .endpointOverride(
                    URI.create("http://" + SERVER.getHost() + ":" + SERVER.getMappedPort(9324)))
                .region(Region.AP_SOUTH_1)
                .credentialsProvider(
                    StaticCredentialsProvider.create(AwsBasicCredentials.create("x", "x")))
                .build();
      }
      topic = "t-" + UUID.randomUUID();
      dead = sqs.createQueue(b -> b.queueName(topic + "-dead")).queueUrl();
      String arn =
          sqs.getQueueAttributes(b -> b.queueUrl(dead).attributeNames(QueueAttributeName.QUEUE_ARN))
              .attributes()
              .get(QueueAttributeName.QUEUE_ARN);
      // The same redrive policy as in infra/terraform/modules/queue.
      String policy =
          "{\"deadLetterTargetArn\":\""
              + arn
              + "\",\"maxReceiveCount\":"
              + Queue.MAX_DELIVERIES
              + "}";
      url =
          sqs.createQueue(b ->
                  b.queueName(topic).attributes(Map.of(QueueAttributeName.REDRIVE_POLICY, policy)))
              .queueUrl();
      queue = another();
    }

    @Override
    Queue another() {
      return new SqsQueue(sqs, Map.of(topic, url));
    }

    @Override
    int deadLetters() {
      return Integer.parseInt(
          sqs.getQueueAttributes(b ->
                  b.queueUrl(dead)
                      .attributeNames(QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES))
              .attributes()
              .get(QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES));
    }
  }
}
