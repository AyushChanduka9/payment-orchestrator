package dev.payorch.worker;

import static dev.payorch.engine.testing.PostgresTestBase.JDBC;
import static dev.payorch.engine.testing.PostgresTestBase.MERCHANT;
import static dev.payorch.engine.testing.PostgresTestBase.addAttempt;
import static dev.payorch.engine.testing.PostgresTestBase.paymentWithAttempt;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import dev.payorch.core.AttemptOutcome;
import dev.payorch.core.GatewayResult;
import dev.payorch.core.StatusAnswer;
import dev.payorch.core.StatusReport;
import dev.payorch.core.UuidV7Generator;
import dev.payorch.engine.OutcomeReport;
import dev.payorch.engine.PaymentRepository;
import dev.payorch.worker.resolver.ResolverConfig;
import dev.payorch.worker.resolver.StatusResolverJob;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** A metric that counts something twice, or something that never happened, is worse than none. */
class EngineMetricsIT {
  final WorkerTestEnv env = new WorkerTestEnv();

  static OutcomeReport report(AttemptOutcome o, String source) {
    return new OutcomeReport(o, "gw_ref", 400L, null, source);
  }

  double count(String name, String... tags) {
    return env.meters.find(name).tags(tags).counters().stream().mapToDouble(c -> c.count()).sum();
  }

  long timed(String name, String... tags) {
    return env.meters.find(name).tags(tags).timers().stream().mapToLong(t -> t.count()).sum();
  }

  UUID created(String method, String instrument) {
    UUID id = UuidV7Generator.generate();
    env.payments.insertPayment(
        id,
        MERCHANT,
        new PaymentRepository.NewPayment(10_000, "INR", method, instrument, "m-" + id, Map.of()));
    return id;
  }

  StatusResolverJob resolver() {
    return new StatusResolverJob(
        env.jdbc,
        env.tx,
        env.payments,
        env.applier,
        env.driver,
        env.gateways.clients(),
        ResolverConfig.defaults(),
        new Random());
  }

  UUID[] unknownFor(int seconds) {
    UUID[] ids = paymentWithAttempt("resolving", "unknown");
    JDBC.update(
        "update payment_attempts set created_at = now() - interval '60 seconds',"
            + " unknown_at = now() - make_interval(secs => ?), next_check_at = now() where id = ?",
        seconds,
        ids[1]);
    JDBC.update(
        "update payments set resolve_deadline = now() + interval '60 seconds' where id = ?",
        ids[0]);
    return ids;
  }

  @Test
  void theSameSuccessReportedByEightThreadsCountsOnce() throws Exception {
    UUID[] ids = paymentWithAttempt("attempt_pending", "pending");
    CountDownLatch go = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(8)) {
      for (int i = 0; i < 8; i++) {
        String source = i % 2 == 0 ? "api" : "webhook";
        pool.submit(() -> {
          go.await();
          return env.applier.applyAttemptOutcome(ids[1], report(AttemptOutcome.SUCCEEDED, source));
        });
      }
      go.countDown();
    }
    assertThat(count("attempts", "gateway", "alpha", "outcome", "succeeded")).isEqualTo(1);
    assertThat(count("payments", "state", "captured", "method", "card")).isEqualTo(1);
    assertThat(count("payment.captures", "gateway", "alpha")).isEqualTo(1);
    assertThat(count("payment.fees.minor", "gateway", "alpha")).isEqualTo(400);
  }

  @Test
  void anOutcomeInsideALargerTransactionCountsOnlyWhenThatCommits() {
    UUID[] rolledBack = paymentWithAttempt("attempt_pending", "pending");
    env.tx.executeWithoutResult(st -> {
      env.applier.applyAttemptOutcome(rolledBack[1], report(AttemptOutcome.SUCCEEDED, "webhook"));
      st.setRollbackOnly();
    });
    assertThat(env.paymentState(rolledBack[0])).isEqualTo("attempt_pending");
    assertThat(count("payments")).isZero();
    assertThat(count("attempts")).isZero();
    assertThat(count("payment.fees.minor")).isZero();

    UUID[] committed = paymentWithAttempt("attempt_pending", "pending");
    env.tx.executeWithoutResult(st -> {
      env.applier.applyAttemptOutcome(committed[1], report(AttemptOutcome.SUCCEEDED, "webhook"));
      assertThat(count("payments")).isZero(); // not yet: this could still roll back
    });
    assertThat(count("payments", "state", "captured")).isEqualTo(1);
  }

  @Test
  void anUnknownAttemptIsAnsweredOnceAndResolvedOnce() {
    UUID[] ids = paymentWithAttempt("attempt_pending", "pending");
    env.applier.applyAttemptOutcome(ids[1], report(AttemptOutcome.UNKNOWN, "api"));
    assertThat(count("attempts", "outcome", "unknown")).isEqualTo(1);
    assertThat(timed("unknown.resolution")).isZero();

    env.applier.applyAttemptOutcome(ids[1], report(AttemptOutcome.SUCCEEDED, "webhook"));
    env.applier.applyAttemptOutcome(ids[1], report(AttemptOutcome.SUCCEEDED, "resolver"));
    assertThat(count("attempts")).isEqualTo(1);
    assertThat(timed("unknown.resolution", "resolved_by", "webhook", "outcome", "succeeded"))
        .isEqualTo(1);
    assertThat(timed("unknown.resolution")).isEqualTo(1);
  }

  @Test
  void resolutionByPollingIsTimedFromTheMomentItBecameUnknown() {
    unknownFor(20);
    env.gateways.alpha.statusBehaviour = id -> new StatusReport(StatusAnswer.SUCCEEDED, "gw", 300L);
    resolver().runOnce();
    assertThat(timed("unknown.resolution", "gateway", "alpha", "resolved_by", "poll")).isEqualTo(1);
    assertThat(env.meters.get("unknown.resolution").timer().totalTime(TimeUnit.SECONDS))
        .isCloseTo(20, within(5.0));
  }

  @Test
  void failoversSayWhetherTheyWaitedForAConfirmation() {
    env.gateways.alpha.behaviour =
        c -> new GatewayResult.Failed(GatewayResult.Failed.Kind.SOFT, "upstream_error");
    env.driver.drive(created("card", "411111"), 10_000);
    assertThat(count("failovers", "from", "alpha", "to", "beta", "reason", "soft_failure"))
        .isEqualTo(1);
    assertThat(timed("attempt.latency", "gateway", "alpha", "method", "card")).isEqualTo(1);
    assertThat(timed("attempt.latency", "gateway", "beta", "method", "card")).isEqualTo(1);

    unknownFor(10);
    env.gateways.alpha.statusBehaviour = id -> StatusReport.of(StatusAnswer.NOT_FOUND);
    resolver().runOnce();
    assertThat(count("failovers", "reason", "confirmed_not_charged")).isEqualTo(1);
    assertThat(count("failovers")).isEqualTo(2);
  }

  @Test
  void aDoubleChargeIsNotACapture() {
    UUID[] ids = paymentWithAttempt("attempt_pending", "failed");
    env.applier.applyAttemptOutcome(
        addAttempt(ids[0], 2, "beta", "pending"), report(AttemptOutcome.SUCCEEDED, "api"));
    double captures = count("payment.captures");
    env.applier.applyAttemptOutcome(ids[1], report(AttemptOutcome.SUCCEEDED, "webhook"));
    env.applier.applyAttemptOutcome(ids[1], report(AttemptOutcome.SUCCEEDED, "webhook"));
    assertThat(count("double.charges.detected", "gateway", "alpha")).isEqualTo(1);
    assertThat(count("payments")).as("only beta's capture").isEqualTo(1);
    assertThat(count("payment.captures")).as("only beta's capture").isEqualTo(captures);
    assertThat(captures).isEqualTo(1);
  }

  @Test
  void parkingAndRunningOutOfGatewaysAreCountedToo() {
    unknownFor(100);
    JDBC.update("update payments set resolve_deadline = now() - interval '1 second'");
    env.gateways.alpha.statusBehaviour = id -> StatusReport.of(StatusAnswer.PENDING);
    resolver().runOnce();
    assertThat(count("payments", "state", "needs_review")).isEqualTo(1);

    for (var g :
        new dev.payorch.engine.testing.ScriptedGateway[] {
          env.gateways.alpha, env.gateways.beta, env.gateways.gamma
        })
      g.behaviour = c -> new GatewayResult.Failed(GatewayResult.Failed.Kind.SOFT, "upstream_error");
    env.driver.drive(created("card", "411111"), 10_000);
    assertThat(count("payments", "state", "failed")).isEqualTo(1);
  }

  @Test
  void labelsComeFromASmallFixedSet() {
    UUID made_up = created("upi", "someone@madeupbank");
    UUID known = created("upi", "someone@arkb");
    env.driver.drive(made_up, 10_000);
    env.driver.drive(known, 10_000);
    assertThat(count("attempts", "bank", "other")).isEqualTo(1);
    assertThat(count("attempts", "bank", "ARKB")).isEqualTo(1);
    String all = env.meters.getMetersAsString();
    assertThat(all).doesNotContain(made_up.toString()).doesNotContain("madeupbank");
  }
}
