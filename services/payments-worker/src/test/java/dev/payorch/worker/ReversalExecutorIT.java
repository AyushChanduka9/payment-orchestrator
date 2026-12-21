package dev.payorch.worker;

import static dev.payorch.engine.testing.PostgresTestBase.JDBC;
import static dev.payorch.engine.testing.PostgresTestBase.paymentWithAttempt;
import static org.assertj.core.api.Assertions.assertThat;

import dev.payorch.gateway.ReversalResult;
import dev.payorch.worker.reversal.ReversalConfig;
import dev.payorch.worker.reversal.ReversalExecutor;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.random.RandomGenerator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Undoing a late charge: void if it has not settled, refund if it has; never twice, never
 * forgotten.
 */
class ReversalExecutorIT {
  final WorkerTestEnv env = new WorkerTestEnv();
  final ReversalConfig config = ReversalConfig.defaults();
  ReversalExecutor executor;

  @BeforeEach
  void setUp() {
    env.gateways.reset();
    executor =
        new ReversalExecutor(
            env.jdbc,
            env.tx,
            env.gateways.clients(),
            config,
            RandomGenerator.of("L64X128MixRandom"));
  }

  /**
   * A failed payment whose late-succeeded attempt on alpha awaits reversal. Returns {payment,
   * attempt, reversal}.
   */
  UUID[] pendingReversal() {
    UUID[] ids = paymentWithAttempt("failed", "succeeded");
    UUID reversal = UUID.randomUUID();
    JDBC.update(
        "insert into reversals (id, payment_id, attempt_id, gateway, reason, amount_minor, next_try_at, created_at, updated_at)"
            + " values (?,?,?,'alpha','late_success',10000, now() - interval '1 second', now(), now())",
        reversal,
        ids[0],
        ids[1]);
    return new UUID[] {ids[0], ids[1], reversal};
  }

  String reversalState(UUID r) {
    return JDBC.queryForObject("select state from reversals where id = ?", String.class, r);
  }

  @Test
  void aVoidThatWorksCompletesTheReversalAndMarksTheAttemptReversed() {
    UUID[] r = pendingReversal();
    assertThat(executor.runOnce()).isEqualTo(1);
    assertThat(env.gateways.alpha.reversalCalls).containsExactly("void:" + r[2]);
    assertThat(reversalState(r[2])).isEqualTo("done");
    assertThat(env.attemptState(r[1])).isEqualTo("reversed");
    assertThat(env.outbox(r[0], "payment.charge_reversed")).isEqualTo(1);
    assertThat(env.paymentState(r[0])).isEqualTo("failed"); // the payment itself is untouched
  }

  @Test
  void whenTheVoidWindowIsClosedItRefundsInstead_withTheSameReversalId() {
    UUID[] r = pendingReversal();
    env.gateways.alpha.reversalBehaviour =
        kind -> kind.equals("void") ? new ReversalResult.WindowClosed() : new ReversalResult.Done();
    executor.runOnce();
    assertThat(env.gateways.alpha.reversalCalls).containsExactly("void:" + r[2], "refund:" + r[2]);
    assertThat(reversalState(r[2])).isEqualTo("done");
    assertThat(JDBC.queryForObject("select kind from reversals where id = ?", String.class, r[2]))
        .isEqualTo("refund");
    assertThat(env.attemptState(r[1])).isEqualTo("reversed");
  }

  @Test
  void aTimeoutIsRetriedLaterWithTheSameId_notForgottenAndNotDoubled() {
    UUID[] r = pendingReversal();
    env.gateways.alpha.reversalBehaviour = kind -> new ReversalResult.Unknown("timeout");
    executor.runOnce();
    assertThat(reversalState(r[2])).isEqualTo("pending");
    var row =
        JDBC.queryForMap(
            "select tries, next_try_at > now() as later from reversals where id = ?", r[2]);
    assertThat(((Number) row.get("tries")).intValue()).isEqualTo(1);
    assertThat(row.get("later")).isEqualTo(true);
    assertThat(executor.runOnce()).isZero(); // not due yet

    JDBC.update(
        "update reversals set next_try_at = now() - interval '1 second' where id = ?", r[2]);
    env.gateways.alpha.reversalBehaviour = kind -> new ReversalResult.Done();
    executor.runOnce();
    assertThat(reversalState(r[2])).isEqualTo("done");
    assertThat(env.gateways.alpha.reversalCalls)
        .allMatch(c -> c.endsWith(r[2].toString())); // one id throughout
  }

  @Test
  void aDefiniteRefusalNeedsAHuman() {
    UUID[] r = pendingReversal();
    env.gateways.alpha.reversalBehaviour =
        kind -> new ReversalResult.Rejected("charge_not_refundable");
    executor.runOnce();
    assertThat(reversalState(r[2])).isEqualTo("needs_review");
    assertThat(
            JDBC.queryForObject(
                "select last_error from reversals where id = ?", String.class, r[2]))
        .contains("charge_not_refundable");
    assertThat(env.attemptState(r[1])).isEqualTo("succeeded"); // the money is still taken
    assertThat(env.outbox(r[0], "payment.reversal_failed")).isEqualTo(1);
  }

  @Test
  void tooManyFailedTriesNeedAHuman() {
    UUID[] r = pendingReversal();
    JDBC.update("update reversals set tries = ? where id = ?", config.maxTries() - 1, r[2]);
    env.gateways.alpha.reversalBehaviour = kind -> new ReversalResult.Unknown("timeout");
    executor.runOnce();
    assertThat(reversalState(r[2])).isEqualTo("needs_review");
  }

  @Test
  void twoExecutorsNeverReverseTheSameChargeTwice() throws Exception {
    List<UUID[]> all = new ArrayList<>();
    for (int i = 0; i < 10; i++) all.add(pendingReversal());
    ExecutorService pool = Executors.newFixedThreadPool(3);
    CountDownLatch go = new CountDownLatch(1);
    List<Future<Integer>> fs = new ArrayList<>();
    for (int i = 0; i < 3; i++) {
      ReversalExecutor e =
          new ReversalExecutor(
              env.jdbc,
              env.tx,
              env.gateways.clients(),
              config,
              RandomGenerator.of("L64X128MixRandom"));
      fs.add(
          pool.submit(() -> {
            go.await();
            int n = 0;
            for (int c; (c = e.runOnce()) > 0; ) n += c;
            return n;
          }));
    }
    go.countDown();
    int handled = 0;
    for (Future<Integer> f : fs) handled += f.get();
    pool.shutdown();
    assertThat(handled).isEqualTo(10);
    assertThat(env.gateways.alpha.reversalCalls).hasSize(10);
    for (UUID[] r : all) assertThat(reversalState(r[2])).isEqualTo("done");
  }
}
