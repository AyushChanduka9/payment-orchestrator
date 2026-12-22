package dev.payorch.worker;

import static dev.payorch.engine.testing.PostgresTestBase.JDBC;
import static dev.payorch.engine.testing.PostgresTestBase.MERCHANT;
import static dev.payorch.engine.testing.PostgresTestBase.paymentWithAttempt;
import static dev.payorch.worker.LedgerIT.balance;
import static org.assertj.core.api.Assertions.assertThat;

import dev.payorch.core.AttemptOutcome;
import dev.payorch.engine.OutcomeReport;
import dev.payorch.engine.RefundRepository;
import dev.payorch.gateway.ReversalResult;
import dev.payorch.worker.reversal.RefundExecutor;
import dev.payorch.worker.reversal.ReversalConfig;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Carrying out a refund: sent with one id however often it is retried, and never in doubt. */
class RefundExecutorIT {
  final WorkerTestEnv env = new WorkerTestEnv();
  final RefundRepository refunds = new RefundRepository(env.jdbc);
  RefundExecutor executor;
  UUID payment;

  @BeforeEach
  void capturedPayment() {
    executor = newExecutor();
    UUID[] ids = paymentWithAttempt("attempt_pending", "pending");
    payment = ids[0];
    env.applier.applyAttemptOutcome(
        ids[1], new OutcomeReport(AttemptOutcome.SUCCEEDED, "gw_1", 200L, null, "test"));
  }

  RefundExecutor newExecutor() {
    return new RefundExecutor(
        env.jdbc, env.tx, env.gateways.clients(), ReversalConfig.defaults(), new Random(1));
  }

  UUID request(long amount) {
    return env.tx.execute(st -> refunds.request(payment, amount).orElseThrow());
  }

  static String state(UUID refund) {
    return JDBC.queryForObject("select state from refunds where id = ?", String.class, refund);
  }

  long reserved() {
    return JDBC.queryForObject(
        "select refund_reserved_minor from payments where id = ?", Long.class, payment);
  }

  static void makeDue(UUID refund) {
    JDBC.update(
        "update refunds set next_try_at = now() - interval '1 second' where id = ?", refund);
  }

  @Test
  void aPartialRefundLeavesThePaymentCaptured_aFullOneMakesItRefunded() {
    UUID first = request(3_000);
    assertThat(balance("refunds_payable:" + MERCHANT)).isEqualTo(-3_000);
    assertThat(executor.runOnce()).isEqualTo(1);
    assertThat(state(first)).isEqualTo("succeeded");
    assertThat(env.paymentState(payment)).isEqualTo("captured");
    assertThat(balance("refunds_payable:" + MERCHANT)).isZero();
    assertThat(balance("gateway_clearing:alpha")).isEqualTo(9_800 - 3_000);
    assertThat(balance("merchant_payable:" + MERCHANT)).isEqualTo(-(9_800 - 3_000));
    assertThat(env.outbox(payment, "payment.refunded")).isZero();

    request(7_000);
    executor.runOnce();
    assertThat(env.paymentState(payment)).isEqualTo("refunded");
    assertThat(env.outbox(payment, "refund.succeeded")).isEqualTo(2);
    assertThat(env.outbox(payment, "payment.refunded")).isEqualTo(1);
    // the gateway keeps its fee, and the merchant bears it
    assertThat(balance("gateway_clearing:alpha")).isEqualTo(-200);
    assertThat(balance("merchant_payable:" + MERCHANT)).isEqualTo(200);
  }

  @Test
  void aPaymentIsNotRefundedWhileAnyPartIsStillPending() {
    request(5_000);
    executor.runOnce();
    UUID second = request(5_000);
    env.gateways.alpha.reversalBehaviour = k -> new ReversalResult.Unknown("timeout");
    executor.runOnce();
    assertThat(state(second)).isEqualTo("pending");
    assertThat(env.paymentState(payment)).isEqualTo("captured");
  }

  @Test
  void aTimeoutIsRetriedWithTheSameId() {
    UUID r = request(3_000);
    env.gateways.alpha.reversalBehaviour = k -> new ReversalResult.Unknown("timeout");
    executor.runOnce();
    assertThat(state(r)).isEqualTo("pending");
    assertThat(reserved()).isEqualTo(3_000);
    assertThat(executor.runOnce()).isZero(); // backing off
    makeDue(r);
    env.gateways.alpha.reversalBehaviour = k -> new ReversalResult.Done();
    executor.runOnce();
    assertThat(state(r)).isEqualTo("succeeded");
    assertThat(env.gateways.alpha.reversalCalls).containsExactly("refund:" + r, "refund:" + r);
  }

  @Test
  void aDefiniteRefusalGivesTheMoneyBackToTheMerchant() {
    UUID r = request(3_000);
    env.gateways.alpha.reversalBehaviour =
        k -> new ReversalResult.Rejected("charge_not_refundable");
    executor.runOnce();
    assertThat(state(r)).isEqualTo("failed");
    assertThat(reserved()).isZero();
    assertThat(balance("refunds_payable:" + MERCHANT)).isZero();
    assertThat(balance("merchant_payable:" + MERCHANT)).isEqualTo(-9_800);
    assertThat(env.outbox(payment, "refund.failed")).isEqualTo(1);
    request(10_000); // the full amount can be asked for again
  }

  @Test
  void ifWeNeverLearnTheResultTheMoneyStaysReserved_becauseItMayHaveMoved() {
    UUID r = request(3_000);
    JDBC.update(
        "update refunds set tries = ? where id = ?", ReversalConfig.defaults().maxTries() - 1, r);
    env.gateways.alpha.reversalBehaviour = k -> new ReversalResult.Unknown("timeout");
    executor.runOnce();
    assertThat(state(r)).isEqualTo("needs_review");
    assertThat(reserved()).isEqualTo(3_000);
    assertThat(balance("refunds_payable:" + MERCHANT)).isEqualTo(-3_000);
    assertThat(env.outbox(payment, "refund.needs_review")).isEqualTo(1);
  }

  @Test
  void ifTwoWorkersFinishTheSameRefundItIsBookedOnce() throws Exception {
    // Worker 1 hangs in the gateway call until its lease has expired; worker 2 takes over.
    UUID r = request(10_000);
    CountDownLatch inCall = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    env.gateways.alpha.reversalBehaviour =
        k -> {
          inCall.countDown();
          try {
            release.await();
          } catch (InterruptedException e) {
            throw new IllegalStateException(e);
          }
          return new ReversalResult.Done();
        };
    try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
      var slow = pool.submit(() -> executor.runOnce());
      inCall.await();
      env.gateways.alpha.reversalBehaviour = k -> new ReversalResult.Done();
      makeDue(r);
      newExecutor().runOnce();
      release.countDown();
      slow.get();
    }
    assertThat(env.gateways.alpha.reversalCalls).containsExactly("refund:" + r, "refund:" + r);
    assertThat(env.paymentState(payment)).isEqualTo("refunded");
    assertThat(env.outbox(payment, "refund.succeeded")).isEqualTo(1);
    assertThat(env.outbox(payment, "payment.refunded")).isEqualTo(1);
    assertThat(balance("gateway_clearing:alpha")).isEqualTo(-200);
  }
}
