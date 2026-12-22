package dev.payorch.engine;

import dev.payorch.core.PaymentMethod;
import dev.payorch.routing.BankBuckets;
import dev.payorch.routing.RoutingStats;
import dev.payorch.routing.StatsWindow;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

/**
 * Routing stats in Redis, shared by every instance.
 *
 * <p>One hash per time slice and bucket, {@code rs:{method}:bank:slice}, holding {@code gateway:s}
 * and {@code gateway:f} counters for every gateway; bank {@code *} is the method level. So a read
 * costs the same however busy a bucket is, and one round trip covers every candidate. Slices expire
 * by themselves.
 *
 * <p>Reads and writes are Lua scripts, not Spring pipelines: Spring opens a new Redis connection
 * for every pipeline, which cost more than the reads themselves (D-044). The braces in the key are
 * a Redis Cluster hash tag: they keep all keys of one script on one node.
 *
 * <p>If Redis fails, reads throw {@link RoutingStats.Unavailable} (the router then uses static
 * priority), writes are dropped, and Redis is left alone for a short pause so an outage cannot add
 * its timeout to every payment.
 */
public final class RedisRoutingStats implements RoutingStats {
  private static final Logger log = LoggerFactory.getLogger(RedisRoutingStats.class);
  private static final RedisScript<Long> RECORD =
      RedisScript.of(
          """
          for _, k in ipairs(KEYS) do
            redis.call('HINCRBY', k, ARGV[1], 1)
            redis.call('PEXPIRE', k, ARGV[2])
          end
          return 1
          """,
          Long.class);

  @SuppressWarnings("rawtypes")
  private static final RedisScript<List> READ =
      RedisScript.of(
          """
          local rows = {}
          for i, k in ipairs(KEYS) do rows[i] = redis.call('HMGET', k, unpack(ARGV)) end
          return rows
          """,
          List.class);

  private static final String ALL_BANKS = "*";
  private static final long DEFAULT_PAUSE_MS = 2_000;

  private final StringRedisTemplate redis;
  private final StatsWindow window;
  private final LongSupplier clock;
  private final long pauseMs;
  private volatile long pausedUntilMs;

  public RedisRoutingStats(StringRedisTemplate redis, StatsWindow window) {
    this(redis, window, System::currentTimeMillis, DEFAULT_PAUSE_MS);
  }

  public RedisRoutingStats(
      StringRedisTemplate redis, StatsWindow window, LongSupplier clock, long pauseMs) {
    this.redis = redis;
    this.window = window;
    this.clock = clock;
    this.pauseMs = pauseMs;
  }

  private static String key(PaymentMethod method, String bank, long slice) {
    return "rs:{" + method.db() + "}:" + bank + ":" + slice;
  }

  /**
   * Exercises the read path before traffic arrives. On a cold JVM the first reads can exceed the
   * short timeout, which would send the first payments to static priority for no real reason.
   */
  public void warmUp() {
    RedisRoutingStats noPause = new RedisRoutingStats(redis, window, clock, 0);
    int failures = 0;
    for (int i = 0; i < 300 && failures < 5; i++) {
      try {
        noPause.read(List.of("warm", "up"), PaymentMethod.CARD, BankBuckets.OTHER);
      } catch (Unavailable e) {
        failures++;
      }
    }
  }

  @Override
  public void record(String gateway, PaymentMethod method, String bank, boolean success) {
    if (paused()) return;
    long slice = window.sliceOf(clock.getAsLong());
    String field = gateway + (success ? ":s" : ":f");
    try {
      redis.execute(
          RECORD,
          List.of(key(method, bank, slice), key(method, ALL_BANKS, slice)),
          field,
          String.valueOf(window.windowMs() * 2));
    } catch (RuntimeException e) {
      degraded("record", e);
    }
  }

  @Override
  public Map<String, GatewayCounts> read(List<String> gateways, PaymentMethod method, String bank) {
    if (paused()) throw new Unavailable("Redis is paused after a failure", null);
    List<Long> slices = window.slices(clock.getAsLong());
    List<String> keys = new ArrayList<>(slices.size() * 2);
    for (String b : List.of(bank, ALL_BANKS)) {
      for (long slice : slices) keys.add(key(method, b, slice));
    }
    List<String> fields = new ArrayList<>(gateways.size() * 2);
    for (String g : gateways) {
      fields.add(g + ":s");
      fields.add(g + ":f");
    }
    List<?> rows;
    try {
      rows = redis.execute(READ, keys, fields.toArray());
    } catch (RuntimeException e) {
      degraded("read", e);
      throw new Unavailable("cannot read routing stats", e);
    }
    Map<String, GatewayCounts> out = new LinkedHashMap<>();
    for (int g = 0; g < gateways.size(); g++) {
      out.put(
          gateways.get(g),
          new GatewayCounts(
              sum(rows.subList(0, slices.size()), g),
              sum(rows.subList(slices.size(), rows.size()), g)));
    }
    return out;
  }

  private Counts sum(List<?> newestFirst, int gateway) {
    List<Counts> slices = new ArrayList<>(newestFirst.size());
    for (Object o : newestFirst) {
      List<?> row = (List<?>) o;
      slices.add(new Counts(count(row.get(2 * gateway)), count(row.get(2 * gateway + 1))));
    }
    return window.sum(slices);
  }

  private static long count(Object v) {
    return v == null ? 0 : Long.parseLong(v.toString());
  }

  private boolean paused() {
    return clock.getAsLong() < pausedUntilMs;
  }

  private void degraded(String op, RuntimeException e) {
    pausedUntilMs = clock.getAsLong() + pauseMs;
    log.warn("routing stats {} failed ({}); static priority for {} ms", op, e.toString(), pauseMs);
  }
}
