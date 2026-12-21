package dev.payorch.worker;

import static org.assertj.core.api.Assertions.assertThat;

import dev.payorch.engine.RedisBreakerStore;
import dev.payorch.routing.BreakerConfig;
import dev.payorch.routing.BreakerStore;
import dev.payorch.routing.BreakerStore.Snapshot;
import dev.payorch.routing.BreakerStore.State;
import dev.payorch.routing.CircuitBreaker;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.random.RandomGenerator;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Chaos test 6: breaker state is shared through Redis, and a dead Redis must never block payments.
 */
@Testcontainers
class RedisBreakerStoreIT {
  @Container
  static GenericContainer<?> redis =
      new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

  static StringRedisTemplate template;

  static StringRedisTemplate templateFor(String host, int port) {
    LettuceConnectionFactory f =
        new LettuceConnectionFactory(
            new RedisStandaloneConfiguration(host, port),
            LettuceClientConfiguration.builder().commandTimeout(Duration.ofMillis(500)).build());
    f.afterPropertiesSet();
    return new StringRedisTemplate(f);
  }

  @BeforeAll
  static void connect() {
    template = templateFor(redis.getHost(), redis.getMappedPort(6379));
  }

  static String key() {
    return "test:" + UUID.randomUUID();
  }

  @Test
  void anUnknownKeyHasNoSnapshot() {
    assertThat(new RedisBreakerStore(template).load(key())).isNull();
  }

  @Test
  void aSnapshotRoundTrips_andIsSharedByASecondInstance() {
    String k = key();
    new RedisBreakerStore(template).save(k, new Snapshot(State.HALF_OPEN, 1234L, 2));
    assertThat(new RedisBreakerStore(template).load(k))
        .isEqualTo(new Snapshot(State.HALF_OPEN, 1234L, 2));
  }

  @Test
  void countsOnlyCoverTheRequestedWindow() {
    BreakerStore store = new RedisBreakerStore(template);
    String k = key();
    store.record(k, 1_000, true);
    store.record(k, 2_000, false);
    store.record(k, 3_000, true);
    store.record(k, 3_000, true); // same millisecond must still count twice
    assertThat(store.counts(k, 2_000, 5_000)).isEqualTo(new BreakerStore.Counts(3, 2));
    assertThat(store.counts(k, 0, 5_000)).isEqualTo(new BreakerStore.Counts(4, 3));
    assertThat(store.counts(k, 4_000, 5_000)).isEqualTo(new BreakerStore.Counts(0, 0));
  }

  @Test
  void stateAndEventsExpireSoAForgottenGatewayDoesNotStayTrippedForever() {
    BreakerStore store = new RedisBreakerStore(template);
    String k = key();
    store.save(k, new Snapshot(State.OPEN, 1L, 0));
    store.record(k, System.currentTimeMillis(), true);
    var keys = template.keys("*" + k + "*");
    assertThat(keys).isNotEmpty();
    for (String redisKey : keys) assertThat(template.getExpire(redisKey)).isPositive();
  }

  @Test
  void theCircuitBreakerOpensHalfOpensAndClosesThroughRedis() {
    AtomicLong now = new AtomicLong(1_000_000);
    BreakerConfig cfg =
        new BreakerConfig(30_000, 10, 0.5, 15_000, 1.0, 2); // probe share 100%: deterministic
    String k = key();
    CircuitBreaker a =
        new CircuitBreaker(
            new RedisBreakerStore(template), cfg, now::get, RandomGenerator.getDefault());
    CircuitBreaker b =
        new CircuitBreaker(
            new RedisBreakerStore(template), cfg, now::get, RandomGenerator.getDefault());

    for (int i = 0; i < 10; i++) a.record(k, true); // instance A sees the failures...
    assertThat(b.state(k)).isEqualTo(State.OPEN); // ...instance B sees the breaker open
    assertThat(b.allow(k)).isFalse();

    now.addAndGet(16_000); // cooldown over
    assertThat(b.allow(k)).isTrue(); // half-open: probe let through
    assertThat(b.state(k)).isEqualTo(State.HALF_OPEN);
    a.record(k, false);
    a.record(k, false);
    assertThat(b.state(k)).isEqualTo(State.CLOSED);
  }

  @Test
  void aDeadRedisFailsOpen_theBreakerReadsClosedAndNothingThrows() {
    StringRedisTemplate dead = templateFor("127.0.0.1", 1); // nothing listens here
    BreakerStore store = new RedisBreakerStore(dead);
    String k = key();
    assertThat(store.load(k)).isNull();
    store.save(k, new Snapshot(State.OPEN, 1L, 0)); // must not throw
    store.record(k, 1L, true); // must not throw
    assertThat(store.counts(k, 0, 10)).isEqualTo(new BreakerStore.Counts(0, 0));

    CircuitBreaker breaker =
        new CircuitBreaker(
            store,
            BreakerConfig.defaults(),
            System::currentTimeMillis,
            RandomGenerator.getDefault());
    for (int i = 0; i < 50; i++) breaker.record(k, true);
    assertThat(breaker.allow(k)).isTrue(); // payments keep flowing without Redis
  }

  @Test
  void afterAFailureRedisIsLeftAloneForAWhile_soAnOutageCannotSlowEveryPayment() {
    StringRedisTemplate mock = org.mockito.Mockito.mock(StringRedisTemplate.class);
    org.mockito.Mockito.when(mock.opsForValue())
        .thenThrow(new org.springframework.data.redis.RedisConnectionFailureException("down"));
    AtomicLong clock = new AtomicLong(1_000);
    BreakerStore store = new RedisBreakerStore(mock, clock::get, 5_000);

    for (int i = 0; i < 20; i++) store.load("g:card"); // 1 real attempt, then 19 skipped
    org.mockito.Mockito.verify(mock, org.mockito.Mockito.times(1)).opsForValue();

    clock.addAndGet(5_001); // pause over: Redis is tried again
    store.load("g:card");
    org.mockito.Mockito.verify(mock, org.mockito.Mockito.times(2)).opsForValue();
  }
}
