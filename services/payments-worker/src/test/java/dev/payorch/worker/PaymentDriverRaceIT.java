package dev.payorch.worker;

import static dev.payorch.engine.testing.PostgresTestBase.paymentWithAttempt;
import static org.assertj.core.api.Assertions.assertThat;

import dev.payorch.core.GatewayResult;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;

/**
 * The request thread, a webhook and the worker can all find the same payment in routing. Exactly
 * one may start the next attempt; the others must step aside, not fail and not disturb it.
 */
class PaymentDriverRaceIT {
  final WorkerTestEnv env = new WorkerTestEnv();

  static GatewayResult slowSuccess() {
    try {
      Thread.sleep(150); // long enough for the losers to look at the winner's pending attempt
    } catch (InterruptedException e) {
      throw new IllegalStateException(e);
    }
    return new GatewayResult.Success("gw_beta", 390);
  }

  @RepeatedTest(10)
  void concurrentDriversStartExactlyOneAttempt_andNobodyFails() throws Exception {
    UUID payment = paymentWithAttempt("routing", "failed")[0]; // alpha tried and failed
    env.gateways.beta.behaviour = c -> slowSuccess();
    CountDownLatch go = new CountDownLatch(1);
    try (ExecutorService pool = Executors.newFixedThreadPool(3)) {
      List<Future<?>> fs = new ArrayList<>();
      for (int i = 0; i < 3; i++) {
        fs.add(
            pool.submit(() -> {
              go.await();
              env.driver.drive(payment, 10_000);
              return null;
            }));
      }
      go.countDown();
      for (Future<?> f : fs) f.get(); // throws if any driver failed
    }
    assertThat(env.gateways.beta.calls).hasSize(1);
    assertThat(env.gateways.gamma.calls).isEmpty();
    assertThat(env.paymentState(payment)).isEqualTo("captured");
    assertThat(env.outbox(payment, "payment.resolving")).as("live attempt was not parked").isZero();
  }

  @Test
  void driveLeavesAnAttemptInFlightAlone_onlyRecoverParksIt() {
    UUID[] ids = paymentWithAttempt("attempt_pending", "pending");
    env.driver.drive(ids[0], 10_000);
    assertThat(env.attemptState(ids[1])).isEqualTo("pending");
    env.driver.recover(ids[0], 10_000);
    assertThat(env.attemptState(ids[1])).isEqualTo("unknown");
    assertThat(env.paymentState(ids[0])).isEqualTo("resolving");
    assertThat(env.gateways.alpha.calls).isEmpty(); // never re-sent
  }
}
