package dev.payorch.engine;

import dev.payorch.core.PaymentMethod;
import dev.payorch.routing.RoutingStats;
import dev.payorch.routing.StatsWindow;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * Routing stats in Redis, shared by every instance.
 *
 * <p>One hash per time slice and bucket, {@code rs:{method}:{bank}:{slice}}, holding {@code
 * gateway:s} and {@code gateway:f} counters for every gateway; bank {@code *} is the method level.
 * So a read costs the same however busy a bucket is, and one pipelined round trip covers every
 * candidate. Slices expire by themselves.
 *
 * <p>If Redis fails, reads throw {@link RoutingStats.Unavailable} (the router then uses static
 * priority), writes are dropped, and Redis is left alone for a short pause so an outage cannot add
 * its timeout to every payment.
 */
public final class RedisRoutingStats implements RoutingStats {
  private static final Logger log = LoggerFactory.getLogger(RedisRoutingStats.class);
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
    return "rs:" + method.db() + ":" + bank + ":" + slice;
  }

  @Override
  public void record(String gateway, PaymentMethod method, String bank, boolean success) {
    if (paused()) return;
    long slice = window.sliceOf(clock.getAsLong());
    String field = gateway + (success ? ":s" : ":f");
    try {
      pipeline(ops -> {
        for (String b : List.of(bank, ALL_BANKS)) {
          String k = key(method, b, slice);
          ops.opsForHash().increment(k, field, 1);
          ops.expire(k, window.windowMs() * 2, TimeUnit.MILLISECONDS);
        }
      });
    } catch (RuntimeException e) {
      degraded("record", e);
    }
  }

  @Override
  public Map<String, GatewayCounts> read(List<String> gateways, PaymentMethod method, String bank) {
    if (paused()) throw new Unavailable("Redis is paused after a failure", null);
    List<Long> slices = window.slices(clock.getAsLong());
    List<Object> hashes;
    try {
      hashes =
          pipeline(ops -> {
            for (String b : List.of(bank, ALL_BANKS)) {
              for (long s : slices) ops.opsForHash().entries(key(method, b, s));
            }
          });
    } catch (RuntimeException e) {
      degraded("read", e);
      throw new Unavailable("cannot read routing stats", e);
    }
    Map<String, GatewayCounts> out = new LinkedHashMap<>();
    for (String g : gateways) {
      out.put(
          g,
          new GatewayCounts(
              sum(hashes.subList(0, slices.size()), g),
              sum(hashes.subList(slices.size(), hashes.size()), g)));
    }
    return out;
  }

  private Counts sum(List<Object> newestFirst, String gateway) {
    List<Counts> slices = new ArrayList<>(newestFirst.size());
    for (Object o : newestFirst) {
      Map<?, ?> h = (Map<?, ?>) o;
      slices.add(new Counts(count(h, gateway + ":s"), count(h, gateway + ":f")));
    }
    return window.sum(slices);
  }

  private static long count(Map<?, ?> hash, String field) {
    Object v = hash.get(field);
    return v == null ? 0 : Long.parseLong(v.toString());
  }

  private interface Commands {
    void run(RedisOperations<String, String> ops);
  }

  private List<Object> pipeline(Commands commands) {
    return redis.executePipelined(
        new SessionCallback<Object>() {
          @Override
          @SuppressWarnings("unchecked")
          public <K, V> Object execute(RedisOperations<K, V> ops) throws DataAccessException {
            commands.run((RedisOperations<String, String>) ops);
            return null; // required by executePipelined: results come from the pipeline
          }
        });
  }

  private boolean paused() {
    return clock.getAsLong() < pausedUntilMs;
  }

  private void degraded(String op, RuntimeException e) {
    pausedUntilMs = clock.getAsLong() + pauseMs;
    log.warn("routing stats {} failed ({}); static priority for {} ms", op, e.toString(), pauseMs);
  }
}
