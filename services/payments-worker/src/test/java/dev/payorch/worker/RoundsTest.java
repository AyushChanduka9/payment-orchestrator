package dev.payorch.worker;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** One slow gateway answer must not make every other payment wait (found by the D-079 trial). */
class RoundsTest {
  @Test
  void aSlowRoundDoesNotDelayTheNext_butTheNumberIsLimited() throws Exception {
    CountDownLatch slow = new CountDownLatch(1);
    CountDownLatch bothRunning = new CountDownLatch(2);
    AtomicInteger started = new AtomicInteger();
    Rounds rounds =
        new Rounds(
            2,
            () -> {
              started.incrementAndGet();
              bothRunning.countDown();
              try {
                slow.await();
              } catch (InterruptedException e) {
                throw new IllegalStateException(e);
              }
              return 0;
            });
    rounds.start();
    rounds.start();
    assertThat(bothRunning.await(5, TimeUnit.SECONDS)).isTrue();
    rounds.start(); // no room: skipped, the next tick tries again
    Thread.sleep(100);
    assertThat(started).hasValue(2);
    slow.countDown();
  }

  @Test
  void aRoundGoesOnUntilNothingIsDue() {
    AtomicInteger left = new AtomicInteger(3);
    assertThat(Rounds.untilNothingIsDue(() -> left.get() == 0 ? 0 : left.getAndDecrement()))
        .isEqualTo(6);
  }

  @Test
  void aFinishedRoundGivesItsPlaceBack() throws Exception {
    CountDownLatch ran = new CountDownLatch(3);
    Rounds rounds =
        new Rounds(
            1,
            () -> {
              ran.countDown();
              return 0;
            });
    for (int i = 0; i < 200 && ran.getCount() > 0; i++) {
      rounds.start();
      Thread.sleep(5);
    }
    assertThat(ran.getCount()).isZero();
  }
}
