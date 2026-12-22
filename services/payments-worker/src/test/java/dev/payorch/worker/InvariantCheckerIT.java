package dev.payorch.worker;

import static dev.payorch.engine.testing.PostgresTestBase.JDBC;
import static dev.payorch.engine.testing.PostgresTestBase.addAttempt;
import static dev.payorch.engine.testing.PostgresTestBase.capture;
import static dev.payorch.engine.testing.PostgresTestBase.paymentWithAttempt;
import static org.assertj.core.api.Assertions.assertThat;

import dev.payorch.core.AttemptOutcome;
import dev.payorch.core.GatewayResult;
import dev.payorch.engine.InvariantChecker;
import dev.payorch.engine.InvariantChecker.Violation;
import dev.payorch.engine.OutcomeReport;
import dev.payorch.engine.testing.BrokenOnPurpose;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** A checker that never complains proves nothing, so each invariant is broken on purpose here. */
@BrokenOnPurpose("that is what it tests")
class InvariantCheckerIT {
  WorkerTestEnv env;
  InvariantChecker checker;

  @BeforeEach
  void clean() {
    env = new WorkerTestEnv();
    checker = new InvariantChecker(JDBC);
  }

  /** A payment that went through the real engine: alpha refuses, beta captures. */
  UUID[] failedOverPayment() {
    UUID[] ids = paymentWithAttempt("attempt_pending", "pending");
    env.applier.applyAttemptOutcome(ids[1], OutcomeReport.of(AttemptOutcome.FAILED, "api"));
    env.gateways.beta.behaviour = c -> new GatewayResult.Success("gw", 300);
    env.driver.drive(ids[0], 10_000);
    assertThat(env.paymentState(ids[0])).isEqualTo("captured");
    return ids;
  }

  void assertReported(String violation, UUID id) {
    assertThat(checker.check()).contains(new Violation(violation, id.toString()));
  }

  @Test
  void correctDataHasNoViolations_evenWithADoubleChargeInTheMiddleOfItsReversal() {
    UUID[] ids = failedOverPayment();
    assertThat(checker.check()).isEmpty();
    env.applier.applyAttemptOutcome(
        ids[1], new OutcomeReport(AttemptOutcome.SUCCEEDED, "gw", 300L, null, "webhook"));
    assertThat(checker.check()).isEmpty();
  }

  @Test
  void twoChargesWithNoReversal() {
    UUID[] ids = failedOverPayment();
    JDBC.update("UPDATE payment_attempts SET state = 'succeeded' WHERE id = ?", ids[1]);
    assertReported("more than one kept charge", ids[0]);
    assertThat(checker.check())
        .extracting(Violation::name)
        .contains("charge without a ledger entry");
  }

  @Test
  void aChargeOnAFailedPaymentThatNobodyGivesBack() {
    UUID[] ids = paymentWithAttempt("failed", "succeeded");
    assertReported("kept charge on a payment that is not captured", ids[1]);
  }

  @Test
  void aCapturedPaymentWhoseChargeWasGivenBack() {
    UUID[] ids = paymentWithAttempt("routing", "pending");
    capture(ids[0], ids[1]);
    JDBC.update("UPDATE payment_attempts SET state = 'reversed' WHERE id = ?", ids[1]);
    assertReported("captured without a kept charge", ids[0]);
  }

  @Test
  void aRefundOnAPaymentThatWasNeverCaptured() {
    UUID[] ids = paymentWithAttempt("failed", "failed");
    JDBC.update(
        "INSERT INTO refunds (id, payment_id, attempt_id, gateway, amount_minor, next_try_at,"
            + " created_at, updated_at) VALUES (gen_random_uuid(), ?, ?, 'alpha', 1, now(), now(), now())",
        ids[0],
        ids[1]);
    assertReported("refunded more than captured", ids[0]);
  }

  @Test
  void anUnknownPastItsDeadlineWithoutReview() {
    UUID[] ids = paymentWithAttempt("attempt_pending", "pending");
    env.applier.applyAttemptOutcome(ids[1], OutcomeReport.of(AttemptOutcome.UNKNOWN, "api"));
    JDBC.update(
        "UPDATE payments SET resolve_deadline = now() - interval '30 seconds' WHERE id = ?",
        ids[0]);
    assertThat(checker.check()).as("the worker may still be about to park it").isEmpty();
    JDBC.update(
        "UPDATE payments SET resolve_deadline = now() - interval '61 seconds' WHERE id = ?",
        ids[0]);
    assertReported("unresolved past its deadline", ids[0]);
  }

  @Test
  void anUnknownAttemptThatNobodyWillCheck() {
    UUID[] ids = paymentWithAttempt("failed", "declined");
    UUID lost = addAttempt(ids[0], 2, "beta", "unknown");
    assertReported("unknown attempt that nobody will check", lost);
  }

  @Test
  void aResolvingPaymentWithNothingToResolve() {
    UUID[] ids = paymentWithAttempt("resolving", "failed");
    assertReported("resolving without an unknown attempt", ids[0]);
  }

  @Test
  void aPaymentThatStoppedMoving() {
    UUID[] ids = paymentWithAttempt("routing", "failed");
    assertThat(checker.check()).isEmpty();
    JDBC.update(
        "UPDATE payments SET updated_at = now() - interval '3 minutes' WHERE id = ?", ids[0]);
    assertReported("payment stopped moving", ids[0]);
  }

  @Test
  void theJobReportsTheCount_andARecoveryClearsIt() {
    var meters = env.meters;
    var job = new dev.payorch.worker.invariants.InvariantJob(checker, meters);
    UUID[] ids = paymentWithAttempt("routing", "failed");
    job.runOnce();
    assertThat(meters.get("invariant.violations").gauge().value()).isZero();
    JDBC.update(
        "UPDATE payments SET updated_at = now() - interval '3 minutes' WHERE id = ?", ids[0]);
    job.runOnce();
    assertThat(meters.get("invariant.violations").gauge().value()).isEqualTo(1);
    env.driver.recover(ids[0], 10_000);
    job.runOnce();
    assertThat(meters.get("invariant.violations").gauge().value()).isZero();
  }
}
