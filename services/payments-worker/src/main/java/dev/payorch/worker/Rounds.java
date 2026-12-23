package dev.payorch.worker;

import java.util.concurrent.Semaphore;
import java.util.function.IntSupplier;

/**
 * Starts a round of a job on every tick, also while earlier rounds are still running.
 *
 * <p>A round lasts as long as its slowest item, which may include a whole charge at another
 * gateway. If the next round waited for it, every other question would be asked late, and with it
 * every failover (D-080). This is safe because rounds never share an item: each claims its own in
 * the database, exactly like two worker processes do.
 */
final class Rounds {
  private final Semaphore free;
  private final IntSupplier job;

  /**
   * @param job does one batch and returns its size; 0 means nothing is due
   */
  Rounds(int atMost, IntSupplier job) {
    this.free = new Semaphore(atMost);
    this.job = job;
  }

  void start() {
    if (!free.tryAcquire()) return;
    Thread.startVirtualThread(() -> {
      try {
        untilNothingIsDue(job);
      } finally {
        free.release();
      }
    });
  }

  static int untilNothingIsDue(IntSupplier job) {
    int total = 0;
    for (int n = job.getAsInt(); n > 0; n = job.getAsInt()) total += n;
    return total;
  }
}
