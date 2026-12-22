package dev.payorch.worker.recon;

import static dev.payorch.engine.testing.PostgresTestBase.DATA_SOURCE;
import static dev.payorch.engine.testing.PostgresTestBase.JDBC;
import static dev.payorch.engine.testing.PostgresTestBase.paymentWithAttempt;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.payorch.engine.testing.BrokenOnPurpose;
import dev.payorch.engine.testing.Gateways;
import dev.payorch.gateway.SettlementReport;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** The job around the matcher: files, runs, reruns, midnight, and what stays open. */
@BrokenOnPurpose("charges are inserted by hand, on past dates, without the ledger")
class ReconJobIT {
  static final LocalDate DAY = LocalDate.of(2026, 1, 10);
  static final Duration GRACE = Duration.ofMinutes(10);
  final Gateways gateways = new Gateways();
  final TransactionTemplate tx =
      new TransactionTemplate(new DataSourceTransactionManager(DATA_SOURCE));
  final ReconJob job = new ReconJob(JDBC, tx, gateways.clients(), GRACE, 1);

  @BeforeEach
  void clean() {
    tx.executeWithoutResult(st -> {
      JDBC.execute("SET LOCAL session_replication_role = replica");
      JDBC.execute(
          "TRUNCATE payments, payment_attempts, refunds,"
              + " reversals, settlement_files, recon_runs, recon_exceptions CASCADE");
    });
  }

  /** A captured charge of 10,000 with fee 200 on alpha, started and learned at the given times. */
  static UUID charge(String createdAt, String completedAt) {
    UUID[] ids = paymentWithAttempt("attempt_pending", "succeeded");
    JDBC.update(
        "update payment_attempts set fee_minor = 200, created_at = ?::timestamptz,"
            + " completed_at = ?::timestamptz where id = ?",
        createdAt,
        completedAt,
        ids[1]);
    return ids[1];
  }

  static UUID charge(String at) {
    return charge(at, at);
  }

  static String row(Object id, long amount, String at) {
    return id + ",,ref,gw,charge," + amount + ",200,INR,card,succeeded," + at + "\n";
  }

  void reports(LocalDate day, String... rows) {
    var before = gateways.alpha.settlementBehaviour;
    String csv = SettlementReport.HEADER + "\n" + String.join("", rows);
    gateways.alpha.settlementBehaviour = d -> d.equals(day) ? csv : before.apply(d);
  }

  static List<String> open() {
    return JDBC.queryForList(
        "select exception_type || ' ' || subject from recon_exceptions where resolved_at is null"
            + " order by 1",
        String.class);
  }

  static int count(String table) {
    return JDBC.queryForObject("select count(*) from " + table, Integer.class);
  }

  static final String AT = "2026-01-10T12:00:00Z";

  @Test
  void aCleanDayLeavesNoExceptions_butTheRunAndTheFileAreKept() {
    UUID a = charge(AT);
    reports(DAY, row(a, 10_000, AT));
    ReconJob.Summary s = job.run("alpha", DAY, GRACE);
    assertThat(s.rows()).isEqualTo(1);
    assertThat(s.openByType()).isEmpty();
    assertThat(open()).isEmpty();
    assertThat(count("recon_runs")).isEqualTo(1);
    assertThat(JDBC.queryForObject("select content from settlement_files", String.class))
        .contains(a.toString());
  }

  @Test
  void findsMoneyMissingOnEitherSide_andWrongAmounts() {
    UUID unreported = charge(AT);
    UUID wrong = charge(AT);
    UUID ghost = charge(AT);
    JDBC.update(
        "update payment_attempts set state = 'failed', fee_minor = null where id = ?", ghost);
    reports(DAY, row(wrong, 10_100, AT), row(ghost, 10_000, AT), row("phantom-1", 5_000, AT));
    job.run("alpha", DAY, GRACE);
    assertThat(open())
        .containsExactlyInAnyOrder(
            "amount_mismatch charge:" + wrong,
            "missing_at_gateway charge:" + unreported,
            "missing_in_engine charge:" + ghost,
            "missing_in_engine charge:phantom-1");
    assertThat(
            JDBC.queryForObject(
                "select details->>'engine_state' from recon_exceptions where attempt_id = ? ",
                String.class,
                ghost))
        .isEqualTo("failed");
    // it reports; it never repairs
    assertThat(
            JDBC.queryForObject(
                "select state from payment_attempts where id = ?", String.class, ghost))
        .isEqualTo("failed");
  }

  @Test
  void rerunningTheSameFileAddsNothing_andACorrectedFileClosesTheException() {
    UUID a = charge(AT);
    reports(DAY, row(a, 10_100, AT));
    job.run("alpha", DAY, GRACE);
    job.run("alpha", DAY, GRACE);
    assertThat(count("settlement_files")).isEqualTo(1);
    assertThat(count("recon_exceptions")).isEqualTo(1);
    assertThat(open()).hasSize(1);

    reports(DAY, row(a, 10_000, AT));
    job.run("alpha", DAY, GRACE);
    assertThat(count("settlement_files")).isEqualTo(2);
    assertThat(open()).isEmpty();
    assertThat(count("recon_exceptions")).isEqualTo(1); // kept as history

    reports(DAY, row(a, 10_100, AT)); // and it reopens if it comes back
    job.run("alpha", DAY, GRACE);
    assertThat(open()).hasSize(1);
  }

  @Test
  void aChargeMadeBeforeMidnightAndLearnedAfterItIsNotFlaggedOnEitherDay() {
    UUID a = charge("2026-01-10T23:59:58Z", "2026-01-11T00:00:03Z");
    reports(DAY, row(a, 10_000, "2026-01-10T23:59:59Z"));
    job.run("alpha", DAY, GRACE);
    job.run("alpha", DAY.plusDays(1), GRACE);
    assertThat(open()).isEmpty();
  }

  @Test
  void aChargeReportedNowhereIsStillFoundNearMidnight() {
    UUID a = charge("2026-01-10T23:59:58Z", "2026-01-11T00:00:03Z");
    job.run("alpha", DAY.plusDays(1), GRACE);
    assertThat(open()).containsExactly("missing_at_gateway charge:" + a);
  }

  @Test
  void refundsAndReversalsAreMatchedByTheirOwnIds() {
    UUID a = charge(AT);
    UUID payment =
        JDBC.queryForObject("select payment_id from payment_attempts where id = ?", UUID.class, a);
    UUID r1 = UUID.randomUUID();
    UUID r2 = UUID.randomUUID();
    for (UUID r : List.of(r1, r2)) {
      JDBC.update(
          "insert into refunds (id, payment_id, attempt_id, gateway, amount_minor, state,"
              + " next_try_at, created_at, updated_at, completed_at)"
              + " values (?,?,?,'alpha',300,'succeeded',now(),?::timestamptz,now(),?::timestamptz)",
          r,
          payment,
          a,
          AT,
          AT);
    }
    String line = "%s,%s,ref,gw,refund,300,0,INR,card,succeeded," + AT + "\n";
    reports(DAY, row(a, 10_000, AT), line.formatted(a, r1));
    job.run("alpha", DAY, GRACE);
    assertThat(open()).containsExactly("missing_at_gateway reversal:" + r2);
  }

  @Test
  void anUnreadableReportFailsTheRunAndChangesNothing() {
    UUID a = charge(AT);
    reports(DAY, row(a, 10_100, AT));
    job.run("alpha", DAY, GRACE);
    gateways.alpha.settlementBehaviour = d -> "<html>502</html>";
    assertThatThrownBy(() -> job.run("alpha", DAY, GRACE)).hasMessageContaining("header");
    assertThat(open()).hasSize(1);
    assertThat(count("recon_runs")).isEqualTo(1);
  }

  @Test
  void theDailyRunCoversEveryGatewayOnce_andSurvivesOneThatIsDown() {
    List<LocalDate> asked = new ArrayList<>();
    gateways.alpha.settlementBehaviour =
        d -> {
          throw new IllegalStateException("alpha is down");
        };
    gateways.beta.settlementBehaviour =
        d -> {
          asked.add(d);
          return SettlementReport.HEADER + "\n";
        };
    LocalDate yesterday =
        JDBC.queryForObject(
            "select ((now() - interval '10 minutes') at time zone 'UTC')::date - 1",
            LocalDate.class);
    assertThat(job.runDue()).isEqualTo(2); // beta and gamma
    assertThat(asked).containsExactly(yesterday);
    assertThat(job.runDue()).isZero(); // beta and gamma are done, alpha is still down

    gateways.alpha.settlementBehaviour = d -> SettlementReport.HEADER + "\n";
    assertThat(job.runDue()).isEqualTo(1); // alpha catches up
  }
}
