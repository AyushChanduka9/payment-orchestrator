package dev.payorch.api;

import static dev.payorch.engine.testing.PostgresTestBase.*;
import static org.assertj.core.api.Assertions.assertThat;

import dev.payorch.core.AttemptOutcome;
import dev.payorch.engine.ApplyResult;
import dev.payorch.engine.ApplyResult.Kind;
import dev.payorch.engine.EngineMetrics;
import dev.payorch.engine.JdbcOutcomeApplier;
import dev.payorch.engine.OutcomeApplier;
import dev.payorch.engine.OutcomeReport;
import dev.payorch.engine.testing.BrokenOnPurpose;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** The failure-semantics tests for the single place where payment state changes. */
class OutcomeApplierIT {

  final OutcomeApplier applier =
      new JdbcOutcomeApplier(
          JDBC,
          new TransactionTemplate(new DataSourceTransactionManager(DATA_SOURCE)),
          EngineMetrics.NONE);

  static OutcomeReport report(AttemptOutcome o, String source) {
    return new OutcomeReport(o, "gw_ref", 400L, null, source);
  }

  String paymentState(UUID p) {
    return JDBC.queryForObject("select state from payments where id = ?", String.class, p);
  }

  String attemptState(UUID a) {
    return JDBC.queryForObject("select state from payment_attempts where id = ?", String.class, a);
  }

  int outbox(UUID p, String type) {
    return JDBC.queryForObject(
        "select count(*) from outbox_events where aggregate_id = ? and event_type = ?",
        Integer.class,
        p,
        type);
  }

  @Test
  void successCapturesAndWritesOneOutboxEvent() {
    UUID[] ids = paymentWithAttempt("attempt_pending", "pending");
    ApplyResult r = applier.applyAttemptOutcome(ids[1], report(AttemptOutcome.SUCCEEDED, "api"));
    assertThat(r.kind()).isEqualTo(Kind.APPLIED);
    assertThat(paymentState(ids[0])).isEqualTo("captured");
    assertThat(attemptState(ids[1])).isEqualTo("succeeded");
    assertThat(
            JDBC.queryForObject(
                "select captured_attempt_id from payments where id=?", UUID.class, ids[0]))
        .isEqualTo(ids[1]);
    assertThat(
            JDBC.queryForObject("select version from payments where id=?", Integer.class, ids[0]))
        .isEqualTo(1);
    assertThat(outbox(ids[0], "payment.captured")).isEqualTo(1);
  }

  @Test
  void declineFailsThePayment() {
    UUID[] ids = paymentWithAttempt("attempt_pending", "pending");
    applier.applyAttemptOutcome(ids[1], report(AttemptOutcome.DECLINED, "api"));
    assertThat(paymentState(ids[0])).isEqualTo("failed");
    assertThat(attemptState(ids[1])).isEqualTo("declined");
    assertThat(outbox(ids[0], "payment.failed")).isEqualTo(1);
  }

  @Test
  void unknownMovesToResolvingNeverToRouting() {
    UUID[] ids = paymentWithAttempt("attempt_pending", "pending");
    applier.applyAttemptOutcome(ids[1], report(AttemptOutcome.UNKNOWN, "api"));
    assertThat(paymentState(ids[0])).isEqualTo("resolving");
    assertThat(attemptState(ids[1])).isEqualTo("unknown");
    assertThat(outbox(ids[0], "payment.resolving")).isEqualTo(1);
  }

  @Test
  void aWebhookResolvesAnUnknownAttempt() {
    UUID[] ids = paymentWithAttempt("resolving", "unknown");
    applier.applyAttemptOutcome(ids[1], report(AttemptOutcome.SUCCEEDED, "webhook"));
    assertThat(paymentState(ids[0])).isEqualTo("captured");
    assertThat(attemptState(ids[1])).isEqualTo("succeeded");
  }

  @Test
  void aConfirmedNotChargedUnknownGoesBackToRouting() {
    UUID[] ids = paymentWithAttempt("resolving", "unknown");
    applier.applyAttemptOutcome(ids[1], report(AttemptOutcome.FAILED, "webhook"));
    assertThat(paymentState(ids[0])).isEqualTo("routing");
    assertThat(attemptState(ids[1])).isEqualTo("failed");
  }

  @Test
  void sameOutcomeTwiceIsADuplicateAndChangesNothing() {
    UUID[] ids = paymentWithAttempt("attempt_pending", "pending");
    applier.applyAttemptOutcome(ids[1], report(AttemptOutcome.SUCCEEDED, "api"));
    ApplyResult again =
        applier.applyAttemptOutcome(ids[1], report(AttemptOutcome.SUCCEEDED, "webhook"));
    assertThat(again.kind()).isEqualTo(Kind.DUPLICATE);
    assertThat(
            JDBC.queryForObject("select version from payments where id=?", Integer.class, ids[0]))
        .isEqualTo(1);
    assertThat(outbox(ids[0], "payment.captured")).isEqualTo(1);
  }

  @Test
  void aSuccessAfterADeclineIsALateSuccess_paymentUnchanged_reversalScheduled() {
    UUID[] ids = paymentWithAttempt("attempt_pending", "pending");
    applier.applyAttemptOutcome(ids[1], report(AttemptOutcome.DECLINED, "api"));
    ApplyResult r =
        applier.applyAttemptOutcome(ids[1], report(AttemptOutcome.SUCCEEDED, "webhook"));
    assertThat(r.kind()).isEqualTo(Kind.LATE_SUCCESS);
    assertThat(paymentState(ids[0])).isEqualTo("failed"); // what the merchant was told stands
    assertThat(attemptState(ids[1])).isEqualTo("succeeded"); // but the charge is real
    assertThat(outbox(ids[0], "payment.captured")).isZero();
    assertThat(outbox(ids[0], "payment.late_success_detected")).isEqualTo(1);
    var rev = JDBC.queryForMap("select * from reversals where attempt_id = ?", ids[1]);
    assertThat(rev.get("state")).isEqualTo("pending");
    assertThat(rev.get("kind")).isEqualTo("void");
    assertThat(rev.get("reason")).isEqualTo("late_success");
    assertThat(rev.get("gateway")).isEqualTo("alpha");
    assertThat(((Number) rev.get("amount_minor")).longValue()).isEqualTo(10_000);
  }

  @Test
  void aSuccessAfterFailoverCaptured_isADoubleCharge_theFirstCaptureStands() {
    UUID[] ids = paymentWithAttempt("attempt_pending", "pending");
    applier.applyAttemptOutcome(ids[1], report(AttemptOutcome.UNKNOWN, "api")); // alpha: timeout
    applier.applyAttemptOutcome(
        ids[1], report(AttemptOutcome.FAILED, "resolver")); // 404: not charged
    UUID beta =
        dev.payorch.engine.testing.PostgresTestBase.addAttempt(ids[0], 2, "beta", "pending");
    JDBC.update(
        "update payments set state = 'attempt_pending' where id = ?", ids[0]); // failover happened
    applier.applyAttemptOutcome(beta, report(AttemptOutcome.SUCCEEDED, "api")); // beta captures

    ApplyResult late =
        applier.applyAttemptOutcome(ids[1], report(AttemptOutcome.SUCCEEDED, "webhook"));

    assertThat(late.kind()).isEqualTo(Kind.LATE_SUCCESS);
    assertThat(paymentState(ids[0])).isEqualTo("captured");
    assertThat(
            JDBC.queryForObject(
                "select captured_attempt_id from payments where id=?", UUID.class, ids[0]))
        .isEqualTo(beta); // the capture the merchant was told about is kept
    assertThat(
            JDBC.queryForObject(
                "select reason from reversals where attempt_id = ?", String.class, ids[1]))
        .isEqualTo("double_charge");
    assertThat(outbox(ids[0], "payment.double_charge_detected")).isEqualTo(1);
  }

  @Test
  void aRepeatedLateSuccessIsADuplicate_oneReversalOnly() {
    UUID[] ids = paymentWithAttempt("attempt_pending", "pending");
    applier.applyAttemptOutcome(ids[1], report(AttemptOutcome.DECLINED, "api"));
    applier.applyAttemptOutcome(ids[1], report(AttemptOutcome.SUCCEEDED, "webhook"));
    assertThat(
            applier.applyAttemptOutcome(ids[1], report(AttemptOutcome.SUCCEEDED, "webhook")).kind())
        .isEqualTo(Kind.DUPLICATE);
    assertThat(
            JDBC.queryForObject(
                "select count(*) from reversals where attempt_id = ?", Integer.class, ids[1]))
        .isEqualTo(1);
  }

  @RepeatedTest(10)
  void concurrentLateSuccessReportsScheduleExactlyOneReversal() throws Exception {
    UUID[] ids = paymentWithAttempt("attempt_pending", "pending");
    applier.applyAttemptOutcome(ids[1], report(AttemptOutcome.FAILED, "api")); // -> routing
    JDBC.update(
        "update payments set state = 'failed', failure_reason = 'no_gateway_available' where id = ?",
        ids[0]);
    ExecutorService pool = Executors.newFixedThreadPool(6);
    CountDownLatch go = new CountDownLatch(1);
    List<Future<ApplyResult>> fs = new ArrayList<>();
    for (int i = 0; i < 6; i++) {
      fs.add(
          pool.submit(() -> {
            go.await();
            return applier.applyAttemptOutcome(ids[1], report(AttemptOutcome.SUCCEEDED, "webhook"));
          }));
    }
    go.countDown();
    int late = 0;
    for (Future<ApplyResult> f : fs) if (f.get().kind() == Kind.LATE_SUCCESS) late++;
    pool.shutdown();
    assertThat(late).isEqualTo(1);
    assertThat(
            JDBC.queryForObject(
                "select count(*) from reversals where attempt_id = ?", Integer.class, ids[1]))
        .isEqualTo(1);
    assertThat(outbox(ids[0], "payment.late_success_detected")).isEqualTo(1);
  }

  @Test
  void enteringResolvingSetsTheDeadlineAndSchedulesTheFirstStatusCheck() {
    UUID[] ids = paymentWithAttempt("attempt_pending", "pending");
    applier.applyAttemptOutcome(ids[1], report(AttemptOutcome.UNKNOWN, "api"));
    var p =
        JDBC.queryForMap(
            "select resolve_deadline > now() as dl from payments where id = ?", ids[0]);
    assertThat(p.get("dl")).isEqualTo(true);
    var a =
        JDBC.queryForMap(
            "select next_check_at is not null as scheduled from payment_attempts where id = ?",
            ids[1]);
    assertThat(a.get("scheduled")).isEqualTo(true);
  }

  @Test
  void aSuccessConfirmedAfterTheDeadlineCapturesAPaymentParkedForReview() {
    UUID[] ids = paymentWithAttempt("needs_review", "unknown");
    ApplyResult r =
        applier.applyAttemptOutcome(ids[1], report(AttemptOutcome.SUCCEEDED, "webhook"));
    assertThat(r.kind()).isEqualTo(Kind.APPLIED);
    assertThat(paymentState(ids[0])).isEqualTo("captured");
  }

  @Test
  @BrokenOnPurpose("the states alone matter here: no next check is set")
  void aFailureVerdictDoesNotAutoResolveAParkedPayment() {
    UUID[] ids = paymentWithAttempt("needs_review", "unknown");
    assertThat(
            applier.applyAttemptOutcome(ids[1], report(AttemptOutcome.FAILED, "resolver")).kind())
        .isEqualTo(Kind.CONFLICT);
    assertThat(paymentState(ids[0])).isEqualTo("needs_review"); // never failed over automatically
  }

  @Test
  void unknownAttemptIsReported() {
    assertThat(
            applier
                .applyAttemptOutcome(UUID.randomUUID(), report(AttemptOutcome.SUCCEEDED, "webhook"))
                .kind())
        .isEqualTo(Kind.UNKNOWN_ATTEMPT);
  }

  /** The gateway's HTTP response and its webhook arrive at the same instant, many times over. */
  @RepeatedTest(25)
  void aResponseRacingAWebhookCapturesExactlyOnce() throws Exception {
    UUID[] ids = paymentWithAttempt("attempt_pending", "pending");
    int racers = 6;
    ExecutorService pool = Executors.newFixedThreadPool(racers);
    CountDownLatch go = new CountDownLatch(1);
    List<Future<ApplyResult>> futures = new ArrayList<>();
    for (int i = 0; i < racers; i++) {
      String source = i % 2 == 0 ? "api" : "webhook";
      futures.add(
          pool.submit(() -> {
            go.await();
            return applier.applyAttemptOutcome(ids[1], report(AttemptOutcome.SUCCEEDED, source));
          }));
    }
    go.countDown();
    int applied = 0;
    for (Future<ApplyResult> f : futures) {
      if (f.get().kind() == Kind.APPLIED) applied++;
    }
    pool.shutdown();
    assertThat(applied).as("exactly one racer applies the change").isEqualTo(1);
    assertThat(paymentState(ids[0])).isEqualTo("captured");
    assertThat(
            JDBC.queryForObject("select version from payments where id=?", Integer.class, ids[0]))
        .isEqualTo(1);
    assertThat(outbox(ids[0], "payment.captured")).isEqualTo(1);
  }

  /** A timeout verdict racing a real success must never leave the payment resolving. */
  @RepeatedTest(25)
  void anUnknownVerdictRacingASuccessEndsCaptured() throws Exception {
    UUID[] ids = paymentWithAttempt("attempt_pending", "pending");
    ExecutorService pool = Executors.newFixedThreadPool(2);
    CountDownLatch go = new CountDownLatch(1);
    Future<ApplyResult> timeout =
        pool.submit(() -> {
          go.await();
          return applier.applyAttemptOutcome(ids[1], report(AttemptOutcome.UNKNOWN, "api"));
        });
    Future<ApplyResult> webhook =
        pool.submit(() -> {
          go.await();
          return applier.applyAttemptOutcome(ids[1], report(AttemptOutcome.SUCCEEDED, "webhook"));
        });
    go.countDown();
    timeout.get();
    webhook.get();
    pool.shutdown();
    assertThat(paymentState(ids[0])).isEqualTo("captured");
    assertThat(attemptState(ids[1])).isEqualTo("succeeded");
  }

  // ---- outbox atomicity -----------------------------------------------------------------------

  @Test
  @BrokenOnPurpose("captures by hand")
  void anOutboxEventExistsIfAndOnlyIfTheStateChangeCommitted() {
    UUID[] ids = paymentWithAttempt("attempt_pending", "pending");
    TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(DATA_SOURCE));
    // A change that rolls back leaves no event and no state change...
    tx.executeWithoutResult(st -> {
      JDBC.update(
          "update payments set state = 'captured', captured_attempt_id = ?, version = version + 1 where id = ?",
          ids[1],
          ids[0]);
      dev.payorch.engine.OutboxWriter.writeForState(
          JDBC, ids[0], ids[1], dev.payorch.core.PaymentState.CAPTURED);
      st.setRollbackOnly();
    });
    assertThat(paymentState(ids[0])).isEqualTo("attempt_pending");
    assertThat(outbox(ids[0], "payment.captured")).isZero();
    // ...and one that commits has both.
    tx.executeWithoutResult(st -> {
      JDBC.update(
          "update payments set state = 'captured', captured_attempt_id = ?, version = version + 1 where id = ?",
          ids[1],
          ids[0]);
      dev.payorch.engine.OutboxWriter.writeForState(
          JDBC, ids[0], ids[1], dev.payorch.core.PaymentState.CAPTURED);
    });
    assertThat(paymentState(ids[0])).isEqualTo("captured");
    assertThat(outbox(ids[0], "payment.captured")).isEqualTo(1);
  }
}
