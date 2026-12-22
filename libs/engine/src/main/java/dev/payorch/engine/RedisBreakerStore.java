package dev.payorch.engine;

import dev.payorch.routing.BreakerStore;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * Circuit-breaker state in Redis, so every API and worker instance sees the same breaker.
 *
 * <p>Layout, per breaker key {@code k}: a string {@code breaker:k:state} = {@code
 * STATE|sinceMs|probes}, and a sorted set {@code breaker:k:events} scored by time, each member
 * {@code <uuid>|F} or {@code <uuid>|S} (the uuid keeps two events in the same millisecond
 * distinct). Both keys carry a TTL, so a gateway nobody calls eventually forgets its history
 * instead of staying tripped forever.
 *
 * <p>FAIL OPEN. The breaker only decides which gateway to prefer; it must never decide whether a
 * payment can be taken. So every Redis error is logged and treated as "no information": the state
 * reads as closed, writes are dropped, counts are zero. With Redis down, traffic simply flows to
 * the highest-priority gateway as it did before breakers existed.
 *
 * <p>After a failure the store stops calling Redis for {@code pauseMs}: otherwise every breaker
 * call during an outage could wait out the client timeout and slow every payment down.
 */
public final class RedisBreakerStore implements BreakerStore {
  private static final Logger log = LoggerFactory.getLogger(RedisBreakerStore.class);
  private static final Duration TTL = Duration.ofMinutes(10);
  private static final long KEEP_EVENTS_MS = 5 * 60_000L;
  private static final long DEFAULT_PAUSE_MS = 5_000L;

  private final StringRedisTemplate redis;
  private final LongSupplier clock;
  private final long pauseMs;
  private volatile long pausedUntilMs;

  public RedisBreakerStore(StringRedisTemplate redis) {
    this(redis, System::currentTimeMillis, DEFAULT_PAUSE_MS);
  }

  public RedisBreakerStore(StringRedisTemplate redis, LongSupplier clock, long pauseMs) {
    this.redis = redis;
    this.clock = clock;
    this.pauseMs = pauseMs;
  }

  private static String stateKey(String key) {
    return "breaker:" + key + ":state";
  }

  private static String eventsKey(String key) {
    return "breaker:" + key + ":events";
  }

  private boolean paused() {
    return clock.getAsLong() < pausedUntilMs;
  }

  @Override
  public Snapshot load(String key) {
    if (paused()) return null;
    try {
      String raw = redis.opsForValue().get(stateKey(key));
      return raw == null ? null : parse(raw);
    } catch (RuntimeException e) {
      degraded("load", e);
      return null;
    }
  }

  @Override
  public Map<String, Snapshot> loadAll(List<String> keys) {
    if (paused()) return Map.of();
    try {
      List<String> raw = redis.opsForValue().multiGet(keys.stream().map(k -> stateKey(k)).toList());
      Map<String, Snapshot> out = new HashMap<>();
      for (int i = 0; raw != null && i < raw.size(); i++) {
        if (raw.get(i) != null) out.put(keys.get(i), parse(raw.get(i)));
      }
      return out;
    } catch (RuntimeException e) {
      degraded("loadAll", e);
      return Map.of();
    }
  }

  private static Snapshot parse(String raw) {
    String[] p = raw.split("\\|");
    return new Snapshot(State.valueOf(p[0]), Long.parseLong(p[1]), Integer.parseInt(p[2]));
  }

  @Override
  public void save(String key, Snapshot s) {
    if (paused()) return;
    try {
      redis
          .opsForValue()
          .set(stateKey(key), s.state() + "|" + s.sinceMs() + "|" + s.probeSuccesses(), TTL);
    } catch (RuntimeException e) {
      degraded("save", e);
    }
  }

  @Override
  public void record(String key, long nowMs, boolean failure) {
    if (paused()) return;
    try {
      String k = eventsKey(key);
      redis.opsForZSet().add(k, UUID.randomUUID() + (failure ? "|F" : "|S"), nowMs);
      redis.opsForZSet().removeRangeByScore(k, 0, nowMs - KEEP_EVENTS_MS); // keep the set small
      redis.expire(k, TTL);
    } catch (RuntimeException e) {
      degraded("record", e);
    }
  }

  @Override
  public Counts counts(String key, long fromMs, long nowMs) {
    if (paused()) return new Counts(0, 0);
    try {
      Set<String> members = redis.opsForZSet().rangeByScore(eventsKey(key), fromMs, nowMs);
      if (members == null) return new Counts(0, 0);
      int failures = 0;
      for (String m : members) if (m.endsWith("|F")) failures++;
      return new Counts(members.size(), failures);
    } catch (RuntimeException e) {
      degraded("counts", e);
      return new Counts(0, 0);
    }
  }

  private void degraded(String op, RuntimeException e) {
    pausedUntilMs = clock.getAsLong() + pauseMs;
    log.warn(
        "breaker store {} failed ({}); treating breakers as closed for {} ms",
        op,
        e.toString(),
        pauseMs);
  }
}
