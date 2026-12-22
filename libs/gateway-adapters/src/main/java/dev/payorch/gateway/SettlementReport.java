package dev.payorch.gateway;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * A gateway's end-of-day report. Kept as received ({@code raw}) next to the parsed rows, so that a
 * difference found later can be traced to the exact file.
 */
public record SettlementReport(String raw, List<Row> rows) {
  public static final String HEADER =
      "charge_id,reversal_id,reference,gateway_ref,type,amount_minor,fee_minor,currency,method,status,occurred_at";

  /**
   * @param chargeId the attempt id, if the gateway tells the truth
   * @param reversalId our refund or reversal id; empty for a charge
   * @param type charge, refund or void
   */
  public record Row(
      String chargeId,
      String reversalId,
      String type,
      long amountMinor,
      long feeMinor,
      String currency,
      String status,
      Instant occurredAt) {}

  /** All or nothing: one unreadable line rejects the file, because skipping it would hide money. */
  public static SettlementReport parse(String csv) {
    if (!csv.startsWith(HEADER + "\n")) {
      throw new IllegalStateException("settlement report: unexpected header");
    }
    if (!csv.endsWith("\n")) {
      throw new IllegalStateException("settlement report: cut off in the last line");
    }
    List<Row> rows = new ArrayList<>();
    List<List<String>> lines = records(csv);
    for (int i = 1; i < lines.size(); i++) {
      List<String> f = lines.get(i);
      try {
        if (f.size() != 11) throw new IllegalArgumentException(f.size() + " fields");
        rows.add(
            new Row(
                f.get(0),
                f.get(1),
                f.get(4),
                Long.parseLong(f.get(5)),
                Long.parseLong(f.get(6)),
                f.get(7),
                f.get(9),
                Instant.parse(f.get(10))));
      } catch (RuntimeException e) {
        throw new IllegalStateException("settlement report: bad record " + (i + 1), e);
      }
    }
    return new SettlementReport(csv, rows);
  }

  /** Splits CSV into records. Quoted fields may contain commas, line breaks and doubled quotes. */
  private static List<List<String>> records(String csv) {
    List<List<String>> out = new ArrayList<>();
    List<String> record = new ArrayList<>();
    StringBuilder field = new StringBuilder();
    boolean quoted = false;
    for (int i = 0; i < csv.length(); i++) {
      char c = csv.charAt(i);
      if (quoted) {
        if (c != '"') field.append(c);
        else if (i + 1 < csv.length() && csv.charAt(i + 1) == '"') field.append(csv.charAt(i++));
        else quoted = false;
      } else if (c == '"') {
        quoted = true;
      } else if (c == ',' || c == '\n') {
        record.add(field.toString());
        field.setLength(0);
        if (c == '\n') {
          out.add(record);
          record = new ArrayList<>();
        }
      } else {
        field.append(c);
      }
    }
    if (quoted) throw new IllegalStateException("settlement report: unclosed quote");
    return out;
  }
}
