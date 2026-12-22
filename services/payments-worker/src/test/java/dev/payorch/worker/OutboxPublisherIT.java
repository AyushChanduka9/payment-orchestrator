package dev.payorch.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.payorch.core.UuidV7Generator;
import dev.payorch.queue.Queue;
import dev.payorch.queue.RedisStreamQueue;
import dev.payorch.worker.outbox.OutboxPublisher;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** The outbox publisher: at-least-once, crash-safe, and safe to run in several copies. */
@Testcontainers
class OutboxPublisherIT {

  @Container
  static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

  @Container
  static GenericContainer<?> redis =
      new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

  static JdbcTemplate jdbc;
  static TransactionTemplate tx;
  static StringRedisTemplate redisTemplate;
  static final String TOPIC = "payorch.events";

  @BeforeAll
  static void setUp() {
    Flyway.configure()
        .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
        .locations("filesystem:../../db/migrations")
        .load()
        .migrate();
    DriverManagerDataSource ds =
        new DriverManagerDataSource(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    jdbc = new JdbcTemplate(ds);
    tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
    LettuceConnectionFactory cf =
        new LettuceConnectionFactory(
            new RedisStandaloneConfiguration(redis.getHost(), redis.getMappedPort(6379)));
    cf.afterPropertiesSet();
    redisTemplate = new StringRedisTemplate(cf);
  }

  @BeforeEach
  void clean() {
    jdbc.update("delete from outbox_events");
    redisTemplate.delete(TOPIC);
  }

  static List<UUID> insertEvents(int n) {
    return IntStream.range(0, n)
        .mapToObj(i -> {
          UUID id = UuidV7Generator.generate();
          jdbc.update(
              "insert into outbox_events (id, aggregate_id, event_type, payload, created_at) values (?,?,?,?::jsonb,?)",
              id,
              UUID.randomUUID(),
              "payment.captured",
              "{\"n\":" + i + "}",
              Timestamp.from(Instant.now()));
          return id;
        })
        .toList();
  }

  static List<MapRecord<String, Object, Object>> stream() {
    var r = redisTemplate.opsForStream().range(TOPIC, Range.unbounded());
    return r == null
        ? List.of()
        : r.stream().map(x -> (MapRecord<String, Object, Object>) (MapRecord<?, ?, ?>) x).toList();
  }

  static int unpublished() {
    return jdbc.queryForObject(
        "select count(*) from outbox_events where published_at is null", Integer.class);
  }

  @Test
  void publishesEveryEventOnceAndMarksThemPublished() {
    List<UUID> ids = insertEvents(5);
    OutboxPublisher publisher =
        new OutboxPublisher(jdbc, tx, new RedisStreamQueue(redisTemplate), TOPIC, 50);
    assertThat(publisher.publishBatch()).isEqualTo(5);
    assertThat(unpublished()).isZero();
    List<MapRecord<String, Object, Object>> messages = stream();
    assertThat(messages).hasSize(5);
    assertThat(
            messages.stream()
                .map(m -> (String) m.getValue().get("event_id"))
                .collect(Collectors.toSet()))
        .isEqualTo(ids.stream().map(UUID::toString).collect(Collectors.toSet()));
    Map<Object, Object> first = messages.get(0).getValue();
    assertThat(first).containsKeys("event_id", "aggregate_id", "type", "payload");
    assertThat(first.get("type")).isEqualTo("payment.captured");

    assertThat(publisher.publishBatch()).isZero(); // nothing left, nothing re-sent
    assertThat(stream()).hasSize(5);
  }

  @Test
  void aCrashBetweenPublishAndMarkRepublishesTheSameEventId() {
    UUID id = insertEvents(1).get(0);
    RedisStreamQueue real = new RedisStreamQueue(redisTemplate);
    Queue diesAfterSending =
        new PublishOnly((topic, message) -> {
          real.publish(topic, message);
          throw new IllegalStateException("process died after XADD, before the row was marked");
        });
    assertThatThrownBy(
            () -> new OutboxPublisher(jdbc, tx, diesAfterSending, TOPIC, 50).publishBatch())
        .isInstanceOf(IllegalStateException.class);
    assertThat(unpublished()).isEqualTo(1); // not marked: it will be sent again
    assertThat(stream()).hasSize(1);

    assertThat(new OutboxPublisher(jdbc, tx, real, TOPIC, 50).publishBatch()).isEqualTo(1);
    assertThat(unpublished()).isZero();
    List<MapRecord<String, Object, Object>> messages = stream();
    assertThat(messages).hasSize(2); // at-least-once: a duplicate, with the SAME event id
    assertThat(messages.stream().map(m -> m.getValue().get("event_id")).collect(Collectors.toSet()))
        .containsExactly(id.toString());
  }

  @Test
  void twoPublishersNeverTakeTheSameRow() throws Exception {
    List<UUID> ids = insertEvents(200);
    Queue queue = new RedisStreamQueue(redisTemplate);
    ExecutorService pool = Executors.newFixedThreadPool(4);
    CountDownLatch go = new CountDownLatch(1);
    List<Future<Integer>> futures =
        IntStream.range(0, 4)
            .mapToObj(i ->
                pool.submit(() -> {
                  go.await();
                  OutboxPublisher p = new OutboxPublisher(jdbc, tx, queue, TOPIC, 10);
                  int total = 0;
                  for (int n; (n = p.publishBatch()) > 0; ) total += n;
                  return total;
                }))
            .toList();
    go.countDown();
    int handled = 0;
    for (Future<Integer> f : futures) handled += f.get();
    pool.shutdown();

    assertThat(handled).isEqualTo(200);
    assertThat(unpublished()).isZero();
    List<String> sent = stream().stream().map(m -> (String) m.getValue().get("event_id")).toList();
    assertThat(sent).hasSize(200); // no duplicates
    assertThat(Set.copyOf(sent))
        .isEqualTo(ids.stream().map(UUID::toString).collect(Collectors.toSet()));
  }
}
