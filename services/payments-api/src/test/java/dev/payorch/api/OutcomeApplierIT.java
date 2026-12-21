package dev.payorch.api;

import static dev.payorch.api.support.PostgresTestBase.*;
import static org.assertj.core.api.Assertions.assertThat;

import dev.payorch.api.payment.ApplyResult;
import dev.payorch.api.payment.ApplyResult.Kind;
import dev.payorch.api.payment.JdbcOutcomeApplier;
import dev.payorch.api.payment.OutcomeApplier;
import dev.payorch.api.payment.OutcomeReport;
import dev.payorch.core.AttemptOutcome;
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
          JDBC, new TransactionTemplate(new DataSourceTransactionManager(DATA_SOURCE)));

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
  void aContradictionChangesNothingAndIsReportedAsConflict() {
    UUID[] ids = paymentWithAttempt("attempt_pending", "pending");
    applier.applyAttemptOutcome(ids[1], report(AttemptOutcome.DECLINED, "api"));
    ApplyResult r =
        applier.applyAttemptOutcome(ids[1], report(AttemptOutcome.SUCCEEDED, "webhook"));
    assertThat(r.kind()).isEqualTo(Kind.CONFLICT);
    assertThat(paymentState(ids[0])).isEqualTo("failed");
    assertThat(attemptState(ids[1])).isEqualTo("declined");
    assertThat(outbox(ids[0], "payment.captured")).isZero();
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
  void anOutboxEventExistsIfAndOnlyIfTheStateChangeCommitted() {
    UUID[] ids = paymentWithAttempt("attempt_pending", "pending");
    TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(DATA_SOURCE));
    // A change that rolls back leaves no event and no state change...
    tx.executeWithoutResult(st -> {
      JDBC.update(
          "update payments set state = 'captured', captured_attempt_id = ?, version = version + 1 where id = ?",
          ids[1],
          ids[0]);
      dev.payorch.api.payment.OutboxWriter.writeForState(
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
      dev.payorch.api.payment.OutboxWriter.writeForState(
          JDBC, ids[0], ids[1], dev.payorch.core.PaymentState.CAPTURED);
    });
    assertThat(paymentState(ids[0])).isEqualTo("captured");
    assertThat(outbox(ids[0], "payment.captured")).isEqualTo(1);
  }
}
