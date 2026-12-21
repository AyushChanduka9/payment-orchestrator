package dev.payorch.core;

import java.security.SecureRandom;
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.random.RandomGenerator;

/**
 * UUIDv7 (RFC 9562): 48-bit Unix-millisecond timestamp, so ids sort by creation time. That keeps
 * database indexes append-mostly and makes ids meaningful in logs.
 *
 * <p>Layout: 48 bits time | 4 bits version (7) | 12 bits counter | 2 bits variant (10) | 62 bits
 * random. The 12-bit counter makes ids strictly increasing even inside one millisecond; if it
 * overflows we borrow the next millisecond rather than repeating or going backwards.
 */
public final class UuidV7Generator {
  private static final UuidV7Generator DEFAULT = new UuidV7Generator();

  private final LongSupplier clock;
  private final RandomGenerator random;
  private long lastMs = -1;
  private int counter;

  public UuidV7Generator() {
    this(System::currentTimeMillis, new SecureRandom());
  }

  public UuidV7Generator(LongSupplier clock, RandomGenerator random) {
    this.clock = clock;
    this.random = random;
  }

  /** Process-wide generator, for code that has no better place to get one. */
  public static UUID generate() {
    return DEFAULT.next();
  }

  public synchronized UUID next() {
    long now = Math.max(clock.getAsLong(), lastMs); // a clock that steps back never reorders ids
    if (now == lastMs) {
      counter++;
      if (counter > 0xFFF) { // 4096 ids in one millisecond: borrow the next one
        now = lastMs + 1;
        counter = random.nextInt(0x800);
      }
    } else {
      counter = random.nextInt(0x800); // top bit clear leaves room to count up
    }
    lastMs = now;
    long msb = (now << 16) | (0x7L << 12) | counter;
    long lsb = (random.nextLong() & 0x3FFF_FFFF_FFFF_FFFFL) | 0x8000_0000_0000_0000L;
    return new UUID(msb, lsb);
  }
}
