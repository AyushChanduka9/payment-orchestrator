package dev.payorch.worker.recon;

import dev.payorch.gateway.SettlementReport.Row;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Compares one day of a gateway's report with our records. Pure: no database, no clock.
 *
 * <p>Two passes, because money can be missing on either side: every reported row must be in our
 * records, and every movement we recorded must be in a report.
 */
public final class ReconMatcher {
  private ReconMatcher() {}

  public enum Kind {
    /** The gateway moved money and we have no record of it: for example a missed ghost success. */
    MISSING_IN_ENGINE,
    /** We recorded a movement the gateway does not report. */
    MISSING_AT_GATEWAY,
    AMOUNT_MISMATCH,
    FEE_MISMATCH,
    /** Both sides know the movement but disagree on whether it happened. */
    STATUS_MISMATCH;

    public String db() {
      return name().toLowerCase(java.util.Locale.ROOT);
    }
  }

  /**
   * One charge, refund or reversal as WE recorded it.
   *
   * @param feeMinor null for refunds and reversals, and for charges without a reported fee
   * @param booked true if we believe the money moved
   */
  public record Movement(
      UUID id,
      UUID attemptId,
      boolean charge,
      long amountMinor,
      Long feeMinor,
      String currency,
      String state,
      boolean booked) {
    String subject() {
      return (charge ? "charge:" : "reversal:") + id;
    }
  }

  public record Difference(
      Kind kind, String subject, UUID attemptId, Map<String, Object> details) {}

  /**
   * @param undecided subjects too recent to judge: neither a difference nor a match yet
   */
  public record Result(List<Difference> differences, Set<String> undecided) {}

  public static String subject(Row r) {
    return r.type().equals("charge") ? "charge:" + r.chargeId() : "reversal:" + r.reversalId();
  }

  /**
   * @param rows the gateway's report for the day
   * @param ours every movement of ours that the rows mention, by subject
   * @param bookedThatDay movements we booked on the day, up to {@code cutoff}
   * @param reportedNearby subjects in the reports of every day the movement could fall on: we may
   *     learn at 00:01 about a charge made at 23:59
   * @param cutoff an unmatched row newer than this may still be on its way to us
   */
  public static Result match(
      List<Row> rows,
      Map<String, Movement> ours,
      List<Movement> bookedThatDay,
      Set<String> reportedNearby,
      Instant cutoff) {
    List<Difference> found = new ArrayList<>();
    Set<String> undecided = new LinkedHashSet<>();
    Map<String, List<Row>> reported = new LinkedHashMap<>();
    for (Row r : rows) reported.computeIfAbsent(subject(r), k -> new ArrayList<>()).add(r);

    reported.forEach((subject, same) -> {
      Movement m = ours.get(subject);
      // Usually one row. If the gateway lists a movement twice, compare the sum: that is what it
      // will pay out or take.
      long amount = same.stream().mapToLong(Row::amountMinor).sum();
      long fee = same.stream().mapToLong(Row::feeMinor).sum();
      Row row = same.get(same.size() - 1);
      boolean moved = !row.status().equals("failed");
      boolean weBooked = m != null && m.booked();

      Map<String, Object> d = new LinkedHashMap<>();
      d.put("gateway_status", row.status());
      d.put("gateway_amount_minor", amount);
      d.put("gateway_fee_minor", fee);
      d.put("gateway_currency", row.currency());
      d.put("occurred_at", row.occurredAt().toString());
      if (same.size() > 1) d.put("rows", same.size());
      if (m != null) {
        d.put("engine_state", m.state());
        d.put("engine_amount_minor", m.amountMinor());
        d.put("engine_fee_minor", m.feeMinor());
        d.put("engine_currency", m.currency());
      }
      UUID attempt = m == null ? null : m.attemptId();

      if (moved && !weBooked) {
        if (row.occurredAt().isAfter(cutoff)) {
          undecided.add(subject); // a webhook or status check may still tell us
        } else {
          boolean weSaidNo = m != null && !m.charge();
          found.add(
              new Difference(
                  weSaidNo ? Kind.STATUS_MISMATCH : Kind.MISSING_IN_ENGINE, subject, attempt, d));
        }
      } else if (!moved && weBooked) {
        found.add(new Difference(Kind.STATUS_MISMATCH, subject, attempt, d));
      } else if (moved) {
        if (amount != m.amountMinor() || !row.currency().equals(m.currency())) {
          found.add(new Difference(Kind.AMOUNT_MISMATCH, subject, attempt, d));
        }
        if (m.charge() && fee != (m.feeMinor() == null ? 0 : m.feeMinor())) {
          found.add(new Difference(Kind.FEE_MISMATCH, subject, attempt, d));
        }
      }
    });

    for (Movement m : bookedThatDay) {
      if (reported.containsKey(m.subject()) || reportedNearby.contains(m.subject())) continue;
      Map<String, Object> d = new LinkedHashMap<>();
      d.put("engine_state", m.state());
      d.put("engine_amount_minor", m.amountMinor());
      d.put("engine_currency", m.currency());
      found.add(new Difference(Kind.MISSING_AT_GATEWAY, m.subject(), m.attemptId(), d));
    }
    return new Result(found, undecided);
  }
}
