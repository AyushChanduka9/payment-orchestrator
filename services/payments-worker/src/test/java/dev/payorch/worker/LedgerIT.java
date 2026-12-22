package dev.payorch.worker;

import static dev.payorch.engine.testing.PostgresTestBase.JDBC;
import static dev.payorch.engine.testing.PostgresTestBase.MERCHANT;
import static dev.payorch.engine.testing.PostgresTestBase.addAttempt;
import static dev.payorch.engine.testing.PostgresTestBase.paymentWithAttempt;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.payorch.core.AttemptOutcome;
import dev.payorch.core.StatusAnswer;
import dev.payorch.core.StatusReport;
import dev.payorch.engine.OutcomeReport;
import dev.payorch.engine.testing.BrokenOnPurpose;
import dev.payorch.worker.resolver.ResolverConfig;
import dev.payorch.worker.resolver.StatusResolverJob;
import dev.payorch.worker.reversal.ReversalConfig;
import dev.payorch.worker.reversal.ReversalExecutor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Every movement of money is booked once, balanced, in the transaction that caused it. */
class LedgerIT {
  final WorkerTestEnv env = new WorkerTestEnv();

  static OutcomeReport success(Long fee) {
    return new OutcomeReport(AttemptOutcome.SUCCEEDED, "gw_ref", fee, null, "test");
  }

  /** Debits minus credits. */
  static long balance(String account) {
    return JDBC.queryForObject(
        "select coalesce(sum(case side when 'debit' then amount_minor else -amount_minor end), 0)"
            + " from ledger_entries where account = ?",
        Long.class,
        account);
  }

  static List<String> events(UUID payment) {
    return JDBC.queryForList(
        "select event from ledger_journals where payment_id = ? order by event",
        String.class,
        payment);
  }

  // ---- what gets booked ----------------------------------------------------------------------

  @Test
  void aCaptureOwesTheMerchantTheAmountMinusTheGatewayFee() {
    UUID[] ids = paymentWithAttempt("attempt_pending", "pending");
    env.applier.applyAttemptOutcome(ids[1], success(200L));
    assertThat(events(ids[0])).containsExactly("capture", "capture_fee");
    assertThat(balance("gateway_clearing:alpha")).isEqualTo(9_800);
    assertThat(balance("merchant_payable:" + MERCHANT)).isEqualTo(-9_800);
    assertThat(balance("gateway_fees:alpha")).isZero(); // passed on to the merchant
    assertThat(
            JDBC.queryForObject(
                "select fee_minor from payment_attempts where id = ?", Long.class, ids[1]))
        .isEqualTo(200);
  }

  @Test
  void aSuccessReportedTwiceIsBookedOnce() {
    UUID[] ids = paymentWithAttempt("attempt_pending", "pending");
    env.applier.applyAttemptOutcome(ids[1], success(200L));
    env.applier.applyAttemptOutcome(ids[1], success(200L));
    assertThat(events(ids[0])).containsExactly("capture", "capture_fee");
  }

  @Test
  void aFailedAttemptBooksNothing() {
    UUID[] ids = paymentWithAttempt("attempt_pending", "pending");
    env.applier.applyAttemptOutcome(ids[1], OutcomeReport.of(AttemptOutcome.DECLINED, "test"));
    assertThat(events(ids[0])).isEmpty();
  }

  @Test
  void aChargeConfirmedByAStatusCheckBooksItsFeeToo() {
    UUID[] ids = paymentWithAttempt("resolving", "unknown");
    JDBC.update(
        "update payment_attempts set next_check_at = now() - interval '1 second' where id = ?",
        ids[1]);
    env.gateways.alpha.statusBehaviour =
        id -> new StatusReport(StatusAnswer.SUCCEEDED, "gw_77", 200L);
    new StatusResolverJob(
            env.jdbc,
            env.tx,
            env.payments,
            env.applier,
            env.driver,
            env.gateways.clients(),
            ResolverConfig.defaults(),
            new Random(1))
        .runOnce();
    assertThat(env.paymentState(ids[0])).isEqualTo("captured");
    assertThat(balance("gateway_clearing:alpha")).isEqualTo(9_800);
    assertThat(
            JDBC.queryForObject(
                "select gateway_ref from payment_attempts where id = ?", String.class, ids[1]))
        .isEqualTo("gw_77");
  }

  @Test
  void aDoubleChargeIsOwedToTheCustomer_neverToTheMerchant_andWeAbsorbItsFee() {
    UUID[] ids = paymentWithAttempt("attempt_pending", "failed"); // alpha: believed not charged
    UUID beta = addAttempt(ids[0], 2, "beta", "pending");
    env.applier.applyAttemptOutcome(beta, success(300L));
    env.applier.applyAttemptOutcome(ids[1], success(200L)); // alpha charged after all
    assertThat(balance("customer_refunds_payable")).isEqualTo(-10_000);
    assertThat(balance("merchant_payable:" + MERCHANT)).isEqualTo(-9_700);

    new ReversalExecutor(
            env.jdbc, env.tx, env.gateways.clients(), ReversalConfig.defaults(), new Random(1))
        .runOnce();
    assertThat(balance("customer_refunds_payable")).isZero();
    assertThat(balance("merchant_payable:" + MERCHANT)).isEqualTo(-9_700);
    assertThat(balance("gateway_fees:alpha")).isEqualTo(200); // our loss
    assertThat(balance("gateway_clearing:alpha")).isEqualTo(-200);
    assertThat(balance("gateway_clearing:beta")).isEqualTo(9_700);
  }

  @Test
  void ifTheStateChangeRollsBackSoDoesTheBooking() {
    UUID[] ids = paymentWithAttempt("attempt_pending", "pending");
    env.tx.executeWithoutResult(st -> {
      env.applier.applyAttemptOutcome(ids[1], success(200L));
      st.setRollbackOnly();
    });
    assertThat(env.paymentState(ids[0])).isEqualTo("attempt_pending");
    assertThat(events(ids[0])).isEmpty();
  }

  /** The same checks the live runs use must accept correct books and notice wrong ones. */
  @Test
  @BrokenOnPurpose("writes journals by hand")
  void theLedgerCheckAcceptsCorrectBooksAndNoticesWrongOnes() throws Exception {
    String check = Files.readString(Path.of("../../db/checks/ledger.sql"));
    aDoubleChargeIsOwedToTheCustomer_neverToTheMerchant_andWeAbsorbItsFee();
    assertThat(JDBC.queryForList(check)).isEmpty();

    paymentWithAttempt("failed", "succeeded"); // a charge nobody booked
    assertThat(JDBC.queryForList(check))
        .extracting(r -> r.get("violation"))
        .contains(
            "charge without a ledger entry",
            "charge without a known fee",
            "gateway_clearing is wrong");
  }

  // ---- what the database refuses, whatever the code does -------------------------------------

  static UUID journal(UUID payment, String... lines) {
    UUID j = UUID.randomUUID();
    StringBuilder sql =
        new StringBuilder(
            "insert into ledger_journals (id, event, ref_id, payment_id, currency) values ('"
                + j
                + "','capture','"
                + UUID.randomUUID()
                + "','"
                + payment
                + "','INR');");
    int n = 1;
    for (String l : lines) {
      sql.append("insert into ledger_entries values ('" + j + "'," + n++ + "," + l + ");");
    }
    JDBC.execute("begin;" + sql + "commit;");
    return j;
  }

  @Test
  void anUnbalancedJournalCannotCommit() {
    UUID p = paymentWithAttempt("failed", "failed")[0];
    assertThatThrownBy(() -> journal(p, "'a','debit',100", "'b','credit',99"))
        .hasMessageContaining("does not balance");
    assertThatThrownBy(() -> journal(p))
        .hasMessageContaining("does not balance"); // no lines at all
    assertThat(events(p)).isEmpty();
  }

  @Test
  @BrokenOnPurpose("writes journals by hand")
  void aBalancedJournalCannotBeUnbalancedLater() {
    UUID p = paymentWithAttempt("failed", "failed")[0];
    UUID j = journal(p, "'a','debit',100", "'b','credit',100");
    assertThatThrownBy(
            () -> JDBC.update("insert into ledger_entries values (?,3,'a','debit',5)", j))
        .hasMessageContaining("does not balance");
  }

  @Test
  @BrokenOnPurpose("writes journals by hand")
  void ledgerLinesCanNeverBeChangedOrDeleted() {
    UUID p = paymentWithAttempt("failed", "failed")[0];
    UUID j = journal(p, "'a','debit',100", "'b','credit',100");
    for (String sql :
        List.of(
            "update ledger_entries set amount_minor = 1 where journal_id = '" + j + "'",
            "delete from ledger_entries where journal_id = '" + j + "'",
            "update ledger_journals set event = 'refund_failed' where id = '" + j + "'",
            "delete from ledger_journals where id = '" + j + "'",
            "truncate ledger_entries")) {
      assertThatThrownBy(() -> JDBC.update(sql)).as(sql).hasMessageContaining("append-only");
    }
  }
}
