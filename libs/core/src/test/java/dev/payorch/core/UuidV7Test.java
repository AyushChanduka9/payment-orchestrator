package dev.payorch.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.random.RandomGenerator;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class UuidV7Test {

  private static UuidV7Generator at(AtomicLong clock) {
    return new UuidV7Generator(clock::get, RandomGenerator.of("L64X128MixRandom"));
  }

  @Test
  void hasVersion7AndRfcVariantAndTheMillisecondTimestamp() {
    AtomicLong clock = new AtomicLong(1_800_000_000_123L);
    UUID id = at(clock).next();
    assertThat(id.version()).isEqualTo(7);
    assertThat(id.variant()).isEqualTo(2);
    assertThat(id.getMostSignificantBits() >>> 16).isEqualTo(1_800_000_000_123L);
  }

  @Test
  void sortsByTimeAcrossMilliseconds() {
    AtomicLong clock = new AtomicLong(1_000_000L);
    UuidV7Generator gen = at(clock);
    String earlier = gen.next().toString();
    clock.addAndGet(1);
    String later = gen.next().toString();
    assertThat(later).isGreaterThan(earlier); // hex text order == byte order == Postgres uuid order
  }

  @Test
  void isStrictlyIncreasingWithinOneMillisecondEvenPastTheCounterLimit() {
    UuidV7Generator gen = at(new AtomicLong(5_000_000L)); // clock never moves
    String previous = "";
    for (int i = 0; i < 20_000; i++) {
      String current = gen.next().toString();
      assertThat(current).isGreaterThan(previous);
      previous = current;
    }
  }

  @Test
  void neverGoesBackwardsWhenTheClockDoes() {
    AtomicLong clock = new AtomicLong(9_000_000L);
    UuidV7Generator gen = at(clock);
    String a = gen.next().toString();
    clock.set(8_000_000L);
    String b = gen.next().toString();
    assertThat(b).isGreaterThan(a);
  }

  @Test
  void isUniqueAcrossThreads() throws Exception {
    UuidV7Generator gen = new UuidV7Generator();
    Set<UUID> all = ConcurrentHashMap.newKeySet();
    List<Thread> threads =
        IntStream.range(0, 8)
            .mapToObj(t ->
                Thread.ofPlatform()
                    .start(() -> {
                      for (int i = 0; i < 20_000; i++) all.add(gen.next());
                    }))
            .toList();
    for (Thread t : threads) t.join();
    assertThat(all).hasSize(8 * 20_000);
    assertThat(new HashSet<>(all)).hasSameSizeAs(all);
  }
}
