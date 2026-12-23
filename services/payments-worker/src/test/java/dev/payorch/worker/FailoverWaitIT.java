package dev.payorch.worker;

import static dev.payorch.engine.testing.PostgresTestBase.JDBC;
import static dev.payorch.engine.testing.PostgresTestBase.MERCHANT;
import static dev.payorch.engine.testing.PostgresTestBase.paymentWithAttempt;
import static org.assertj.core.api.Assertions.assertThat;

import dev.payorch.core.AttemptOutcome;
import dev.payorch.core.GatewayResult;
import dev.payorch.core.StatusAnswer;
import dev.payorch.core.StatusReport;
import dev.payorch.core.UuidV7Generator;
import dev.payorch.engine.ApplyResult;
import dev.payorch.engine.FailoverWaitConfig;
import dev.payorch.engine.FailoverWaitConfig.Mode;
import dev.payorch.engine.OutcomeReport;
import dev.payorch.engine.PaymentRepository;
import dev.payorch.worker.resolver.RefusalFollowUpJob;
import dev.payorch.worker.resolver.ResolverConfig;
import dev.payorch.worker.resolver.StatusResolverJob;
import dev.payorch.worker.reversal.ReversalConfig;
import dev.payorch.worker.reversal.ReversalExecutor;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** "Not charged" is believed only once it has stood long enough, and is checked afterwards too. */
class FailoverWaitIT {
  static final StatusReport CHARGED = new StatusReport(StatusAnswer.SUCCEEDED, "gw", 300L);
  static final StatusReport REFUSED = StatusReport.of(StatusAnswer.FAILED);

  WorkerTestEnv env;
  StatusResolverJob resolver;
  RefusalFollowUpJob followUp;

  @BeforeEach
  void fixedTenSeconds() {
    use(FailoverWaitConfig.of(Mode.FIXED, 10));
  }

  @AfterEach
  void noOwnLimit() {
    JDBC.update("UPDATE merchants SET failover_risk_limit = NULL");
  }

  void use(FailoverWaitConfig waits) {
    env = new WorkerTestEnv(null, waits);
    resolver =
        new StatusResolverJob(
            env.jdbc,
            env.tx,
            env.payments,
            env.applier,
            env.driver,
            env.clients,
            ResolverConfig.defaults(),
            new Random(1));
    followUp = new RefusalFollowUpJob(env.jdbc, env.tx, env.applier, env.clients, env.refusals, 20);
    env.gateways.alpha.behaviour =
        c -> new GatewayResult.Failed(GatewayResult.Failed.Kind.SOFT, "rate_limited");
    env.gateways.alpha.statusBehaviour = id -> REFUSED;
  }

  /** A new payment that alpha refuses. */
  UUID pay() {
    UUID id = UuidV7Generator.generate();
    env.payments.insertPayment(
        id,
        MERCHANT,
        new PaymentRepository.NewPayment(10_000, "INR", "card", "411111", id.toString(), null));
    env.driver.drive(id, 10_000);
    return id;
  }

  Map<String, Object> refusal(UUID payment) {
    return JDBC.queryForMap(
        "SELECT r.* FROM gateway_refusals r JOIN payment_attempts a ON a.id = r.attempt_id"
            + " WHERE a.payment_id = ? AND a.attempt_no = 1",
        payment);
  }

  /** Time passes in small steps while both jobs run, as in reality. */
  void live(int seconds) {
    for (int i = 0; i < seconds; i++) {
      env.pass(1);
      resolver.runOnce();
      followUp.runOnce();
    }
  }

  void webhook(UUID payment, AttemptOutcome says) {
    UUID attempt =
        JDBC.queryForObject(
            "SELECT id FROM payment_attempts WHERE payment_id = ? AND attempt_no = 1",
            UUID.class,
            payment);
    env.applier.applyAttemptOutcome(attempt, new OutcomeReport(says, "gw", 300L, null, "webhook"));
  }

  @Test
  void aRefusalIsNotBelievedBeforeTheWaitIsOver() {
    UUID p = pay();
    assertThat(env.paymentState(p)).isEqualTo("resolving");
    live(9);
    assertThat(env.gateways.beta.calls).isEmpty();
    live(3);
    assertThat(env.gateways.beta.calls).hasSize(1);
    assertThat(env.paymentState(p)).isEqualTo("captured");
    assertThat(refusal(p)).containsEntry("wait_reason", "fixed").containsEntry("wait_seconds", 10);
  }

  @Test
  void aChargeDuringTheWaitIsCaptured_noSecondGatewayNoReversal() {
    UUID p = pay();
    live(3);
    env.gateways.alpha.statusBehaviour = id -> CHARGED;
    live(3);
    assertThat(env.paymentState(p)).isEqualTo("captured");
    assertThat(env.gateways.beta.calls).isEmpty();
    assertThat(JDBC.queryForObject("SELECT count(*) FROM reversals", Integer.class)).isZero();
    assertThat(refusal(p)).containsEntry("charged_question", 5);
  }

  @Test
  void aSecondRefusalDoesNotShortenTheWait() {
    UUID p = pay();
    env.pass(1);
    webhook(p, AttemptOutcome.FAILED);
    webhook(p, AttemptOutcome.FAILED);
    assertThat(env.paymentState(p)).isEqualTo("resolving");
    assertThat(env.gateways.beta.calls).isEmpty();
  }

  /** The webhook may have been written before the money moved. */
  @Test
  void afterTheWaitOnlyAFreshAnswerAllowsFailover_notALateWebhook() {
    UUID p = pay();
    env.pass(11);
    webhook(p, AttemptOutcome.FAILED);
    assertThat(env.paymentState(p)).isEqualTo("resolving");
    env.gateways.alpha.statusBehaviour = id -> CHARGED;
    resolver.runOnce(); // asked again at once
    assertThat(env.paymentState(p)).isEqualTo("captured");
    assertThat(env.gateways.beta.calls).isEmpty();
  }

  @Test
  void withoutAnyAnswerItNeverFailsOver_andEndsWithAPerson() {
    UUID p = pay();
    env.gateways.alpha.statusBehaviour = id -> StatusReport.of(StatusAnswer.UNAVAILABLE);
    live(90);
    assertThat(env.paymentState(p)).isEqualTo("needs_review");
    assertThat(env.gateways.beta.calls).isEmpty();
  }

  @Test
  void notFoundIsDoubtedAsWell_onTopOfTheFiveSecondRule() {
    env.gateways.alpha.behaviour = c -> new GatewayResult.Unknown("timeout");
    env.gateways.alpha.statusBehaviour = id -> StatusReport.of(StatusAnswer.NOT_FOUND);
    UUID p = pay();
    live(12);
    assertThat(refusal(p)).containsEntry("kind", "not_found");
    assertThat(env.gateways.beta.calls).isEmpty();
    live(12);
    assertThat(env.paymentState(p)).isEqualTo("captured");
    assertThat(env.gateways.beta.calls).hasSize(1);
  }

  @Test
  void aRequestTheGatewayNeverAcceptedIsNotDoubted() {
    env.gateways.alpha.behaviour =
        c -> new GatewayResult.Failed(GatewayResult.Failed.Kind.CONFIG, "unsupported_method");
    UUID p = pay();
    assertThat(env.paymentState(p)).isEqualTo("captured");
    assertThat(JDBC.queryForObject("SELECT count(*) FROM gateway_refusals", Integer.class))
        .isZero();
  }

  @Test
  void aHardDeclineStillEndsThePaymentAtOnce() {
    env.gateways.alpha.behaviour = c -> new GatewayResult.Declined("insufficient_funds");
    assertThat(env.paymentState(pay())).isEqualTo("failed");
  }

  /** Today only a webhook or the settlement report would find this charge. */
  @Test
  void aLateChargeWithALostWebhookIsFoundAndSentBack() {
    use(FailoverWaitConfig.of(Mode.FIXED, 0));
    UUID p = pay();
    assertThat(env.paymentState(p)).isEqualTo("captured"); // at beta, at once
    live(10);
    env.gateways.alpha.statusBehaviour = id -> CHARGED;
    live(12);
    assertThat(refusal(p)).containsEntry("charged_question", 20);
    ReversalExecutor reverser =
        new ReversalExecutor(
            env.jdbc, env.tx, env.clients, ReversalConfig.defaults(), new Random(2));
    reverser.runOnce();
    assertThat(JDBC.queryForMap("SELECT reason, state FROM reversals"))
        .containsEntry("reason", "double_charge")
        .containsEntry("state", "done");
  }

  @Test
  void aRefusalCountsAsKeptOnlyAfterTheLastQuestion() {
    use(FailoverWaitConfig.of(Mode.FIXED, 0));
    UUID p = pay();
    live(100);
    assertThat(refusal(p).get("stayed_no_at")).isNull();
    env.pass(100);
    followUp.runOnce();
    env.pass(401);
    env.gateways.alpha.statusBehaviour = id -> StatusReport.of(StatusAnswer.UNAVAILABLE);
    followUp.runOnce();
    assertThat(refusal(p).get("stayed_no_at")).isNull(); // no answer is not a "no"
    env.pass(16);
    env.gateways.alpha.statusBehaviour = id -> REFUSED;
    followUp.runOnce();
    assertThat(refusal(p).get("stayed_no_at")).isNotNull();
    assertThat(refusal(p).get("next_check_at")).isNull();
  }

  @Test
  void twoWorkersAtOnceFailOverOnce() throws Exception {
    List<UUID> all = new ArrayList<>();
    for (int i = 0; i < 10; i++) all.add(pay());
    env.pass(11);
    try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
      List<Future<?>> running = new ArrayList<>();
      for (int i = 0; i < 4; i++) running.add(threads.submit(() -> resolver.runOnce()));
      for (Future<?> f : running) f.get();
    }
    assertThat(env.gateways.beta.calls).hasSize(10);
    for (UUID p : all) assertThat(env.paymentState(p)).isEqualTo("captured");
  }

  @Test
  void aWorkerThatDiesDuringTheWaitLosesNothing_theNextOneKeepsTheSameWait() {
    UUID p = pay();
    live(4);
    // It takes the next question, then dies before the answer.
    env.gateways.alpha.statusBehaviour =
        id -> {
          throw new AssertionError("killed");
        };
    env.pass(1);
    try {
      resolver.runOnce();
    } catch (AssertionError killed) {
      // the process is gone; everything it knew is in the database
    }
    env.gateways.alpha.statusBehaviour = id -> REFUSED;
    live(4);
    assertThat(env.gateways.beta.calls).isEmpty(); // not earlier because of the restart
    live(35); // the dead worker's claim expires after 30 seconds
    assertThat(env.gateways.beta.calls).hasSize(1);
    assertThat(env.paymentState(p)).isEqualTo("captured");
  }

  // ---- learned ---------------------------------------------------------------------------------

  /** Fills the evidence directly; the engine only ever reads the finished rows. */
  void learned(String kind, int kept, int charged, Integer question, int daysAgo) {
    JDBC.update(
        "WITH p AS (INSERT INTO payments (id, merchant_id, amount_minor, currency, method, instrument,"
            + "   customer_ref, state, created_at, updated_at)"
            + "  SELECT gen_random_uuid(), ?, 100, 'INR', 'card', '4', 'history', 'failed', now(), now()"
            + "  FROM generate_series(1, ?) RETURNING id),"
            + " a AS (INSERT INTO payment_attempts (id, payment_id, gateway, attempt_no, state,"
            + "   created_at, updated_at)"
            + "  SELECT gen_random_uuid(), id, 'alpha', 1, 'failed', now(), now() FROM p RETURNING id),"
            + " n AS (SELECT id, row_number() OVER () AS i FROM a)"
            + " INSERT INTO gateway_refusals (attempt_id, gateway, kind, said_no_at, wait_seconds,"
            + "   wait_reason, seen_refusals, seen_missed, risk_bound, risk_limit, believed_at,"
            + "   stayed_no_at, charged_at, charged_question)"
            + "  SELECT id, 'alpha', ?, now() - make_interval(days => ?, secs => i / 1000.0), 0, 'fixed',"
            + "   0, 0, 1, 0.005, now(), CASE WHEN i > ? THEN now() END, CASE WHEN i <= ? THEN now() END,"
            + "   CASE WHEN i <= ? THEN ?::int END FROM n",
        MERCHANT,
        kept + charged,
        kind,
        daysAgo,
        charged,
        charged,
        charged,
        question);
  }

  @Test
  void anUnknownGatewayWaitsLongest_aProvenOneNotAtAll() {
    use(FailoverWaitConfig.of(Mode.LEARNED, 0));
    assertThat(refusal(pay()))
        .containsEntry("wait_seconds", 30)
        .containsEntry("wait_reason", "too_little_evidence");

    use(FailoverWaitConfig.of(Mode.LEARNED, 0));
    learned("refused", 700, 0, null, 1);
    UUID p = pay();
    assertThat(refusal(p)).containsEntry("wait_seconds", 0).containsEntry("wait_reason", "proven");
    assertThat(refusal(p)).containsEntry("seen_refusals", 700L);
    assertThat(env.paymentState(p)).isEqualTo("captured");
  }

  @Test
  void waitsAsLongAsThisGatewaysRecordRequires_perKindOfRefusal() {
    use(FailoverWaitConfig.of(Mode.LEARNED, 0));
    learned("refused", 900, 40, 5, 1);
    learned("not_found", 900, 0, null, 1);
    assertThat(refusal(pay())).containsEntry("wait_seconds", 5).containsEntry("seen_missed", 0L);
    assertThat(env.refusals.evidenceView())
        .extracting(m -> m.get("kind") + " " + m.get("learned_wait_seconds"))
        .containsExactly("not_found 0", "refused 5");
  }

  @Test
  void aMerchantCanAcceptMoreRisk_orLess() {
    use(FailoverWaitConfig.of(Mode.LEARNED, 0));
    learned("refused", 700, 0, null, 1);
    JDBC.update("UPDATE merchants SET failover_risk_limit = 0.001 WHERE id = ?", MERCHANT);
    assertThat(refusal(pay())).containsEntry("wait_seconds", 30);
  }

  @Test
  void oldEvidenceDoesNotCount() {
    use(FailoverWaitConfig.of(Mode.LEARNED, 0));
    learned("refused", 700, 0, null, 8);
    assertThat(refusal(pay())).containsEntry("wait_seconds", 30);
  }

  @Test
  void aGatewayThatSuddenlyTakesBackRefusalsLosesItsGoodName() {
    use(FailoverWaitConfig.of(Mode.LEARNED, 0));
    learned("refused", 3_000, 0, null, 1);
    assertThat(env.refusals.forgetOutdatedEvidence()).isZero();
    learned("refused", 150, 6, 10, 0);
    assertThat(env.refusals.forgetOutdatedEvidence()).isEqualTo(1);
    assertThat(env.refusals.forgetOutdatedEvidence()).isZero(); // once per change
    assertThat(refusal(pay())).containsEntry("wait_seconds", 30);
  }

  @Test
  void switchedOffNothingIsRecordedAndNothingWaits() {
    use(FailoverWaitConfig.of(Mode.OFF, 0));
    UUID p = pay();
    assertThat(env.paymentState(p)).isEqualTo("captured");
    assertThat(JDBC.queryForObject("SELECT count(*) FROM gateway_refusals", Integer.class))
        .isZero();
  }

  @Test
  void theCallerIsToldThatWeDoubt() {
    UUID[] ids = paymentWithAttempt("attempt_pending", "pending");
    ApplyResult r =
        env.applier.applyAttemptOutcome(ids[1], OutcomeReport.of(AttemptOutcome.FAILED, "api"));
    assertThat(r.kind()).isEqualTo(ApplyResult.Kind.DOUBTED);
  }
}
