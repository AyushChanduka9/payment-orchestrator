package dev.payorch.worker;

import static dev.payorch.core.PaymentMethod.CARD;
import static dev.payorch.core.PaymentMethod.UPI;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.payorch.engine.RedisRoutingStats;
import dev.payorch.engine.RoutingRedis;
import dev.payorch.routing.AdaptiveRouter;
import dev.payorch.routing.GatewayAvailability;
import dev.payorch.routing.GatewayOption;
import dev.payorch.routing.RoutingConfig;
import dev.payorch.routing.RoutingDecision;
import dev.payorch.routing.RoutingRequest;
import dev.payorch.routing.RoutingStats;
import dev.payorch.routing.RoutingStats.Counts;
import dev.payorch.routing.RoutingStrategy;
import dev.payorch.routing.StatsWindow;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Routing stats are shared through Redis, and a dead or hung Redis cannot hold up a payment. */
@Testcontainers
class RedisRoutingStatsIT {
  @Container
  static GenericContainer<?> redis =
      new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

  static RoutingRedis connection;
  final AtomicLong now = new AtomicLong(1_000_000_000L);

  @BeforeAll
  static void connect() {
    connection =
        new RoutingRedis(redis.getHost(), redis.getMappedPort(6379), Duration.ofMillis(500));
  }

  @AfterAll
  static void close() {
    connection.destroy();
  }

  @BeforeEach
  void clean() {
    connection.template().getConnectionFactory().getConnection().serverCommands().flushAll();
  }

  RedisRoutingStats stats() {
    return new RedisRoutingStats(connection.template(), StatsWindow.defaults(), now::get, 2_000);
  }

  @Test
  void anotherInstanceSeesTheCounts_perBankAndPerMethod() {
    RedisRoutingStats a = stats();
    a.record("alpha", CARD, "nimbus", true);
    a.record("alpha", CARD, "nimbus", false);
    a.record("alpha", CARD, "vertex", true);
    a.record("beta", CARD, "nimbus", true);
    a.record("alpha", UPI, "ARKB", false);

    var seen = stats().read(List.of("alpha", "beta", "gamma"), CARD, "nimbus");
    assertThat(seen.get("alpha").bank()).isEqualTo(new Counts(1, 1));
    assertThat(seen.get("alpha").method()).isEqualTo(new Counts(2, 1));
    assertThat(seen.get("beta").bank()).isEqualTo(new Counts(1, 0));
    assertThat(seen.get("gamma").method()).isEqualTo(Counts.NONE);
  }

  @Test
  void resultsLeaveTheWindow_andKeysExpire() {
    RedisRoutingStats s = stats();
    s.record("alpha", CARD, "nimbus", false);
    now.addAndGet(30_000);
    s.record("alpha", CARD, "nimbus", true);
    assertThat(s.read(List.of("alpha"), CARD, "nimbus").get("alpha").bank())
        .isEqualTo(new Counts(1, 1));
    now.addAndGet(30_000); // the first result is now 60 s old
    assertThat(s.read(List.of("alpha"), CARD, "nimbus").get("alpha").bank())
        .isEqualTo(new Counts(1, 0));

    var keys = connection.template().keys("rs:*");
    assertThat(keys).isNotEmpty();
    for (String k : keys) assertThat(connection.template().getExpire(k)).isPositive();
  }

  @Test
  void concurrentWritersLoseNothing() throws Exception {
    RedisRoutingStats s = stats();
    try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
      List<Future<?>> fs = new ArrayList<>();
      for (int t = 0; t < 8; t++) {
        fs.add(
            pool.submit(() -> {
              for (int i = 0; i < 50; i++) s.record("alpha", CARD, "nimbus", i % 2 == 0);
            }));
      }
      for (Future<?> f : fs) f.get();
    }
    assertThat(s.read(List.of("alpha"), CARD, "nimbus").get("alpha").bank())
        .isEqualTo(new Counts(200, 200));
  }

  @Test
  void aHungRedisCostsOneShortTimeout_thenRoutingIsStaticUntilItRecovers() {
    RoutingRedis fast =
        new RoutingRedis(redis.getHost(), redis.getMappedPort(6379), Duration.ofMillis(50));
    try {
      RedisRoutingStats s =
          new RedisRoutingStats(fast.template(), StatsWindow.defaults(), now::get, 2_000);
      for (int i = 0; i < 100; i++) s.record("alpha", CARD, "nimbus", false);
      AdaptiveRouter router =
          new AdaptiveRouter(
              new RoutingConfig(RoutingStrategy.SUCCESS_RATE, 0.03, 0.98, 20, 20, 0, 500),
              (m, c) ->
                  List.of(
                      new GatewayOption("alpha", 1, true, 200, 200),
                      new GatewayOption("beta", 2, true, 190, 200)),
              GatewayAvailability.ALWAYS,
              s,
              new Random(1));
      RoutingRequest request = new RoutingRequest(CARD, "INR", 10_000, "411111", Set.of());
      assertThat(router.choose(request)).contains("beta");

      redis.getDockerClient().pauseContainerCmd(redis.getContainerId()).exec();
      try {
        long start = System.nanoTime();
        for (int i = 0; i < 50; i++) {
          RoutingDecision d = router.decide(request);
          assertThat(d.chosen()).isEqualTo("alpha"); // static priority
          assertThat(d.statsAvailable()).isFalse();
        }
        // 50 decisions, one 50 ms timeout. Without the pause it would be 50 of them (2.5 s).
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(1));
      } finally {
        redis.getDockerClient().unpauseContainerCmd(redis.getContainerId()).exec();
      }
      now.addAndGet(2_001); // pause over
      assertThat(router.choose(request)).contains("beta");
    } finally {
      fast.destroy();
    }
  }

  @Test
  void anUnreachableRedisIsReportedNotHidden() {
    RoutingRedis dead = new RoutingRedis("127.0.0.1", 1, Duration.ofMillis(50));
    try {
      RoutingStats s = new RedisRoutingStats(dead.template(), StatsWindow.defaults());
      s.record("alpha", CARD, "nimbus", true); // dropped, must not throw
      assertThatThrownBy(() -> s.read(List.of("alpha"), CARD, "nimbus"))
          .isInstanceOf(RoutingStats.Unavailable.class);
    } finally {
      dead.destroy();
    }
  }

  @Test
  void readsAndWritesReuseOneConnection() {
    RedisRoutingStats s = stats();
    s.record("alpha", CARD, "nimbus", true);
    long before = connectionsReceived();
    for (int i = 0; i < 50; i++) {
      s.record("alpha", CARD, "nimbus", true);
      s.read(List.of("alpha", "beta"), CARD, "nimbus");
    }
    assertThat(connectionsReceived() - before).isLessThan(5);
  }

  private static long connectionsReceived() {
    return Long.parseLong(
        connection
            .template()
            .getConnectionFactory()
            .getConnection()
            .serverCommands()
            .info("stats")
            .getProperty("total_connections_received"));
  }
}
