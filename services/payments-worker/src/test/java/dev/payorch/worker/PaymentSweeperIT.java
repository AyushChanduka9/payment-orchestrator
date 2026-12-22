package dev.payorch.worker;

import static dev.payorch.engine.testing.PostgresTestBase.JDBC;
import static dev.payorch.engine.testing.PostgresTestBase.paymentWithAttempt;
import static org.assertj.core.api.Assertions.assertThat;

import dev.payorch.engine.testing.BrokenOnPurpose;
import dev.payorch.worker.sweeper.PaymentSweeper;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Chaos test 1: a process dies mid-payment; the worker finishes or safely parks what it left. */
class PaymentSweeperIT {
  final WorkerTestEnv env = new WorkerTestEnv();
  PaymentSweeper sweeper;

  @BeforeEach
  void setUp() {
    env.gateways.reset();
    sweeper =
        new PaymentSweeper(
            env.jdbc, env.driver, Duration.ofSeconds(15), 20, Duration.ofSeconds(10));
  }

  static void makeStale(UUID payment) {
    JDBC.update(
        "update payments set updated_at = now() - interval '2 minutes' where id = ?", payment);
  }

  @Test
  void aPaymentThatDiedMidAttemptIsParkedAsResolvingWithoutCallingAnyGateway() {
    UUID[] ids = paymentWithAttempt("attempt_pending", "pending");
    makeStale(ids[0]);
    assertThat(sweeper.runOnce()).isGreaterThanOrEqualTo(1);
    assertThat(env.paymentState(ids[0])).isEqualTo("resolving");
    assertThat(env.attemptState(ids[1])).isEqualTo("unknown");
    assertThat(env.gateways.alpha.calls).isEmpty();
    assertThat(env.gateways.beta.calls).isEmpty();
    assertThat(
            JDBC.queryForObject(
                "select next_check_at is not null from payment_attempts where id = ?",
                Boolean.class,
                ids[1]))
        .isTrue();
  }

  @Test
  void aPaymentStuckInRoutingIsContinued() {
    UUID[] ids =
        paymentWithAttempt("routing", "failed"); // alpha already tried and definitely failed
    makeStale(ids[0]);
    sweeper.runOnce();
    assertThat(env.paymentState(ids[0])).isEqualTo("captured");
    assertThat(env.gateways.beta.calls).hasSize(1);
    assertThat(env.gateways.alpha.calls).isEmpty();
  }

  @Test
  void aFreshInFlightPaymentIsLeftAlone() {
    UUID[] ids = paymentWithAttempt("attempt_pending", "pending");
    sweeper.runOnce();
    assertThat(env.paymentState(ids[0])).isEqualTo("attempt_pending");
  }

  @Test
  @BrokenOnPurpose("the states alone matter here: no deadline or next check is set")
  void resolvingAndFailedPaymentsAreNotTheSweepersBusiness() {
    UUID[] resolving = paymentWithAttempt("resolving", "unknown");
    UUID[] failed = paymentWithAttempt("failed", "declined");
    makeStale(resolving[0]);
    makeStale(failed[0]);
    sweeper.runOnce();
    assertThat(env.paymentState(resolving[0])).isEqualTo("resolving");
    assertThat(env.paymentState(failed[0])).isEqualTo("failed");
    assertThat(env.gateways.alpha.calls).isEmpty();
  }
}
