package dev.payorch.worker;

import static dev.payorch.engine.testing.PostgresTestBase.JDBC;
import static dev.payorch.engine.testing.PostgresTestBase.paymentWithAttempt;
import static org.assertj.core.api.Assertions.assertThat;

import dev.payorch.core.StatusAnswer;
import dev.payorch.core.StatusReport;
import dev.payorch.worker.resolver.ResolverConfig;
import dev.payorch.worker.resolver.StatusResolverJob;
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

/** Chaos test 3 and its neighbours: nothing fails over until the gateway CONFIRMS "not charged". */
class StatusResolverJobIT {
  final WorkerTestEnv env = new WorkerTestEnv();
  final ResolverConfig config = ResolverConfig.defaults();
  StatusResolverJob job;

  @BeforeEach
  void setUp() {
    env.gateways.reset();
    job =
        new StatusResolverJob(
            env.jdbc,
            env.tx,
            env.payments,
            env.applier,
            env.driver,
            env.gateways.clients(),
            config,
            RandomGenerator.of("L64X128MixRandom"));
  }

  /** A payment parked in resolving whose first status check is due now. */
  UUID[] resolving(int ageSeconds, int deadlineInSeconds) {
    UUID[] ids = paymentWithAttempt("resolving", "unknown");
    JDBC.update(
        "update payment_attempts set created_at = now() - make_interval(secs => ?), next_check_at = now() - interval '1 second' where id = ?",
        ageSeconds,
        ids[1]);
    JDBC.update(
        "update payments set resolve_deadline = now() + make_interval(secs => ?) where id = ?",
        deadlineInSeconds,
        ids[0]);
    return ids;
  }

  @Test
  void ghostSuccess_statusSaysSucceeded_capturesWithoutAnyFailover() {
    UUID[] ids = resolving(10, 60);
    env.gateways.alpha.statusBehaviour = id -> new StatusReport(StatusAnswer.SUCCEEDED, "gw", 300L);
    assertThat(job.runOnce()).isEqualTo(1);
    assertThat(env.paymentState(ids[0])).isEqualTo("captured");
    assertThat(env.attemptState(ids[1])).isEqualTo("succeeded");
    assertThat(env.gateways.alpha.calls).isEmpty();
    assertThat(env.gateways.beta.calls).isEmpty();
    assertThat(env.gateways.gamma.calls).isEmpty();
  }

  @Test
  void confirmedNotCharged_404_failsOverToTheNextGatewayAndNeverReChargesTheFirst() {
    UUID[] ids = resolving(10, 60);
    env.gateways.alpha.statusBehaviour = id -> StatusReport.of(StatusAnswer.NOT_FOUND);
    job.runOnce();
    assertThat(env.attemptState(ids[1])).isEqualTo("failed");
    assertThat(env.gateways.alpha.statusCalls).containsExactly(ids[1]);
    assertThat(env.gateways.alpha.calls).isEmpty(); // the doubtful attempt is never re-sent
    assertThat(env.gateways.beta.calls).hasSize(1); // the failover happened only after confirmation
    assertThat(env.paymentState(ids[0])).isEqualTo("captured");
  }

  @Test
  void aNotFoundThatIsTooFreshIsNotBelieved() {
    UUID[] ids = resolving(1, 60); // attempt is 1s old; the minimum is 5s
    env.gateways.alpha.statusBehaviour = id -> StatusReport.of(StatusAnswer.NOT_FOUND);
    job.runOnce();
    assertThat(env.paymentState(ids[0])).isEqualTo("resolving");
    assertThat(env.gateways.beta.calls).isEmpty();
  }

  @org.junit.jupiter.api.RepeatedTest(40)
  void pendingAndAnErroringStatusApiNeverAllowFailover_andTheNextCheckIsBackedOff() {
    for (StatusAnswer a : new StatusAnswer[] {StatusAnswer.PENDING, StatusAnswer.UNAVAILABLE}) {
      UUID[] ids = resolving(30, 60);
      env.gateways.alpha.statusBehaviour = id -> StatusReport.of(a);
      job.runOnce();
      assertThat(env.paymentState(ids[0])).as(a.name()).isEqualTo("resolving");
      assertThat(env.attemptState(ids[1])).isEqualTo("unknown");
      var row =
          JDBC.queryForMap(
              "select check_count,"
                  + " next_check_at > now() - interval '2 seconds' as rescheduled,"
                  + " next_check_at < now() + interval '11 seconds' as within_cap"
                  + " from payment_attempts where id = ?",
              ids[1]);
      // Full jitter may legitimately pick a near-zero delay, so assert the bounds, not "later":
      // rescheduled by the backoff (within the 10s cap), not the 30s claim lease, not left stale.
      assertThat(((Number) row.get("check_count")).intValue()).isEqualTo(1);
      assertThat(row.get("rescheduled")).isEqualTo(true);
      assertThat(row.get("within_cap")).isEqualTo(true);
    }
    assertThat(env.gateways.beta.calls).isEmpty();
    assertThat(env.gateways.gamma.calls).isEmpty();
  }

  @Test
  void hardDeclineFoundByTheResolverEndsThePayment() {
    UUID[] ids = resolving(10, 60);
    env.gateways.alpha.statusBehaviour = id -> StatusReport.of(StatusAnswer.DECLINED);
    job.runOnce();
    assertThat(env.paymentState(ids[0])).isEqualTo("failed");
    assertThat(env.gateways.beta.calls).isEmpty();
  }

  @Test
  void pastTheDeadlineStillUnknown_parksForReview_neverFailsOver() {
    UUID[] ids = resolving(90, -1);
    env.gateways.alpha.statusBehaviour = id -> StatusReport.of(StatusAnswer.UNAVAILABLE);
    job.runOnce();
    assertThat(env.paymentState(ids[0])).isEqualTo("needs_review");
    assertThat(env.attemptState(ids[1])).isEqualTo("unknown");
    assertThat(env.outbox(ids[0], "payment.needs_review")).isEqualTo(1);
    assertThat(env.gateways.beta.calls).isEmpty();
  }

  @Test
  void aConclusiveAnswerStillWinsEvenPastTheDeadline() {
    UUID[] ids = resolving(90, -1);
    env.gateways.alpha.statusBehaviour = id -> new StatusReport(StatusAnswer.SUCCEEDED, "gw", 300L);
    job.runOnce();
    assertThat(env.paymentState(ids[0])).isEqualTo("captured");
  }

  @Test
  void aParkedPaymentIsRecheckedAndCapturedIfProofOfChargeAppears() {
    UUID[] ids = paymentWithAttempt("needs_review", "unknown");
    JDBC.update(
        "update payment_attempts set created_at = now() - interval '10 minutes', next_check_at = now() - interval '1 second' where id = ?",
        ids[1]);
    env.gateways.alpha.statusBehaviour = id -> new StatusReport(StatusAnswer.SUCCEEDED, "gw", 300L);
    job.runOnce();
    assertThat(env.paymentState(ids[0])).isEqualTo("captured");
  }

  @Test
  void aParkedPaymentIsNeverFailedOverEvenWhenTheGatewayNowSaysNotCharged() {
    UUID[] ids = paymentWithAttempt("needs_review", "unknown");
    JDBC.update(
        "update payment_attempts set created_at = now() - interval '10 minutes', next_check_at = now() - interval '1 second' where id = ?",
        ids[1]);
    env.gateways.alpha.statusBehaviour = id -> StatusReport.of(StatusAnswer.NOT_FOUND);
    job.runOnce();
    assertThat(env.paymentState(ids[0])).isEqualTo("needs_review");
    assertThat(env.gateways.beta.calls).isEmpty();
  }

  @Test
  void aCheckIsNotDueUntilItsTime() {
    UUID[] ids = resolving(10, 60);
    JDBC.update(
        "update payment_attempts set next_check_at = now() + interval '1 minute' where id = ?",
        ids[1]);
    assertThat(job.runOnce()).isZero();
    assertThat(env.gateways.alpha.statusCalls).isEmpty();
  }

  @Test
  void fourConcurrentJobsCheckEachAttemptOnce() throws Exception {
    List<UUID[]> all = new ArrayList<>();
    for (int i = 0; i < 12; i++) all.add(resolving(10, 60));
    env.gateways.alpha.statusBehaviour = id -> new StatusReport(StatusAnswer.SUCCEEDED, "gw", 300L);
    ExecutorService pool = Executors.newFixedThreadPool(4);
    CountDownLatch go = new CountDownLatch(1);
    List<Future<Integer>> fs = new ArrayList<>();
    for (int i = 0; i < 4; i++) {
      StatusResolverJob j =
          new StatusResolverJob(
              env.jdbc,
              env.tx,
              env.payments,
              env.applier,
              env.driver,
              env.gateways.clients(),
              new ResolverConfig(
                  config.minNotFoundAge(),
                  config.backoffBase(),
                  config.backoffCap(),
                  config.claimLease(),
                  config.needsReviewRecheck(),
                  3,
                  config.driveBudget()),
              RandomGenerator.of("L64X128MixRandom"));
      fs.add(
          pool.submit(() -> {
            go.await();
            int n = 0;
            for (int c; (c = j.runOnce()) > 0; ) n += c;
            return n;
          }));
    }
    go.countDown();
    int checked = 0;
    for (Future<Integer> f : fs) checked += f.get();
    pool.shutdown();
    assertThat(checked).isEqualTo(12);
    assertThat(env.gateways.alpha.statusCalls).hasSize(12);
    for (UUID[] ids : all) assertThat(env.paymentState(ids[0])).isEqualTo("captured");
  }
}
