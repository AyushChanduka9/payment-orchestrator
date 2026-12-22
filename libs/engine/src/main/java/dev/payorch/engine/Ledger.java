package dev.payorch.engine;

import dev.payorch.core.UuidV7Generator;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The double-entry books. Like {@link OutboxWriter}, always called INSIDE the transaction that
 * changes the state, so "the payment is captured" and "the capture is booked" can never disagree.
 *
 * <p>Chart of accounts (D-048):
 *
 * <ul>
 *   <li>{@code gateway_clearing:<gateway>}: what the gateway still owes us. Debit = it holds money.
 *   <li>{@code merchant_payable:<merchant>}: what we owe the merchant (a credit balance).
 *   <li>{@code gateway_fees:<gateway>}: fees. Passed on to the merchant for a capture, so they net
 *       to zero; what remains is fees on reversed charges, which we absorb.
 *   <li>{@code refunds_payable:<merchant>}: refunds promised but not yet confirmed.
 *   <li>{@code customer_refunds_payable}: charges we must give back because they were a mistake.
 * </ul>
 *
 * <p>The database enforces the rest: a journal balances or its transaction fails, each (event,
 * reference) is booked at most once, and lines are never changed.
 */
public final class Ledger {
  private static final String CUSTOMERS = "customer_refunds_payable";

  private Ledger() {}

  private record Line(String account, String side, long amount) {}

  /** A capture the merchant was told about: they are owed the amount minus the gateway's fee. */
  public static void capture(
      JdbcTemplate jdbc, UUID attempt, UUID payment, String gateway, UUID merchant, Money m) {
    move(
        jdbc,
        "capture",
        attempt,
        payment,
        m.currency(),
        clearing(gateway),
        owed(merchant),
        m.amount());
    if (m.fee() > 0) {
      List<Line> lines = new ArrayList<>();
      // the gateway keeps its fee ...
      lines.add(new Line(fees(gateway), "debit", m.fee()));
      lines.add(new Line(clearing(gateway), "credit", m.fee()));
      // ... and the merchant bears it
      lines.add(new Line(owed(merchant), "debit", m.fee()));
      lines.add(new Line(fees(gateway), "credit", m.fee()));
      post(jdbc, "capture_fee", attempt, payment, m.currency(), lines);
    }
  }

  /**
   * A charge that should not exist: it belongs to the customer. We, not the merchant, pay its fee.
   */
  public static void lateCharge(
      JdbcTemplate jdbc, UUID attempt, UUID payment, String gateway, Money m) {
    move(
        jdbc,
        "late_charge",
        attempt,
        payment,
        m.currency(),
        clearing(gateway),
        CUSTOMERS,
        m.amount());
    if (m.fee() > 0) {
      move(
          jdbc,
          "late_charge_fee",
          attempt,
          payment,
          m.currency(),
          fees(gateway),
          clearing(gateway),
          m.fee());
    }
  }

  public static void lateChargeReversed(
      JdbcTemplate jdbc,
      UUID reversal,
      UUID payment,
      String gateway,
      String currency,
      long amount) {
    move(
        jdbc,
        "late_charge_reversed",
        reversal,
        payment,
        currency,
        CUSTOMERS,
        clearing(gateway),
        amount);
  }

  /** The merchant gives up the money at once; the customer has not received it yet. */
  public static void refundRequested(
      JdbcTemplate jdbc, UUID refund, UUID payment, UUID merchant, String currency, long amount) {
    move(
        jdbc,
        "refund_requested",
        refund,
        payment,
        currency,
        owed(merchant),
        refunds(merchant),
        amount);
  }

  public static void refundSucceeded(
      JdbcTemplate jdbc,
      UUID refund,
      UUID payment,
      UUID merchant,
      String gateway,
      String currency,
      long amount) {
    move(
        jdbc,
        "refund_succeeded",
        refund,
        payment,
        currency,
        refunds(merchant),
        clearing(gateway),
        amount);
  }

  /** The gateway definitely refused: the merchant gets the money back. */
  public static void refundFailed(
      JdbcTemplate jdbc, UUID refund, UUID payment, UUID merchant, String currency, long amount) {
    move(
        jdbc,
        "refund_failed",
        refund,
        payment,
        currency,
        refunds(merchant),
        owed(merchant),
        amount);
  }

  /** Amount and fee of one charge, in minor units. */
  public record Money(long amount, long fee, String currency) {}

  private static String clearing(String gateway) {
    return "gateway_clearing:" + gateway;
  }

  private static String fees(String gateway) {
    return "gateway_fees:" + gateway;
  }

  private static String owed(UUID merchant) {
    return "merchant_payable:" + merchant;
  }

  private static String refunds(UUID merchant) {
    return "refunds_payable:" + merchant;
  }

  private static void move(
      JdbcTemplate jdbc,
      String event,
      UUID ref,
      UUID payment,
      String currency,
      String debit,
      String credit,
      long amount) {
    post(
        jdbc,
        event,
        ref,
        payment,
        currency,
        List.of(new Line(debit, "debit", amount), new Line(credit, "credit", amount)));
  }

  private static void post(
      JdbcTemplate jdbc, String event, UUID ref, UUID payment, String currency, List<Line> lines) {
    UUID journal = UuidV7Generator.generate();
    jdbc.update(
        "INSERT INTO ledger_journals (id, event, ref_id, payment_id, currency) VALUES (?,?,?,?,?)",
        journal,
        event,
        ref,
        payment,
        currency);
    List<Object[]> rows = new ArrayList<>();
    for (Line l : lines) {
      rows.add(new Object[] {journal, rows.size() + 1, l.account(), l.side(), l.amount()});
    }
    jdbc.batchUpdate(
        "INSERT INTO ledger_entries (journal_id, line_no, account, side, amount_minor)"
            + " VALUES (?,?,?,?,?)",
        rows);
  }
}
