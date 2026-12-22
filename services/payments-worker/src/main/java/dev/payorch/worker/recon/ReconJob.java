package dev.payorch.worker.recon;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.payorch.core.UuidV7Generator;
import dev.payorch.engine.GatewayClients;
import dev.payorch.gateway.SettlementReport;
import dev.payorch.gateway.SettlementReport.Row;
import dev.payorch.worker.recon.ReconMatcher.Difference;
import dev.payorch.worker.recon.ReconMatcher.Movement;
import dev.payorch.worker.recon.ReconMatcher.Result;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Compares each gateway's daily settlement report with our records and stores every difference: the
 * last safety net, for whatever the status resolver and webhooks both missed.
 *
 * <p>It only REPORTS. It never changes a payment or the ledger: the report itself can be wrong, and
 * a job that quietly repaired the books would also hide the bug that broke them (D-051).
 *
 * <p>Order matters. The report is fetched first and our records are read afterwards, so a movement
 * in the report has had time to reach us; anything newer than the grace period is left for a later
 * run. All results of a run are written in one transaction, and rerunning is always safe.
 */
public class ReconJob {
  private static final Logger log = LoggerFactory.getLogger(ReconJob.class);
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final Duration CLOCK_SKEW = Duration.ofMinutes(1);

  /** Everything we recorded for one gateway, in one shape. */
  private static final String MOVEMENTS =
      """
      SELECT * FROM (
        SELECT a.id, a.id AS attempt_id, true AS charge, p.amount_minor, a.fee_minor, p.currency,
               a.state, a.state IN ('succeeded', 'reversed') AS booked, a.created_at, a.completed_at
          FROM payment_attempts a JOIN payments p ON p.id = a.payment_id WHERE a.gateway = ?
        UNION ALL
        SELECT r.id, r.attempt_id, false, r.amount_minor, NULL, p.currency,
               r.state, r.state = 'succeeded', r.created_at, r.completed_at
          FROM refunds r JOIN payments p ON p.id = r.payment_id WHERE r.gateway = ?
        UNION ALL
        SELECT r.id, r.attempt_id, false, r.amount_minor, NULL, p.currency,
               r.state, r.state = 'done', r.created_at, r.completed_at
          FROM reversals r JOIN payments p ON p.id = r.payment_id WHERE r.gateway = ?
      ) m
      """;

  /**
   * @param undecided rows too recent to judge
   * @param openByType differences found by this run
   */
  public record Summary(
      String gateway, LocalDate date, int rows, int undecided, Map<String, Integer> openByType) {}

  private record Booked(Movement movement, Instant createdAt, Instant completedAt) {}

  private final JdbcTemplate jdbc;
  private final TransactionTemplate tx;
  private final GatewayClients gateways;
  private final Duration grace;
  private final int lookbackDays;

  /**
   * @param grace how long after a day ends it is reconciled; must exceed the resolution deadline
   * @param lookbackDays how many past days to catch up on if the worker was down
   */
  public ReconJob(
      JdbcTemplate jdbc,
      TransactionTemplate tx,
      GatewayClients gateways,
      Duration grace,
      int lookbackDays) {
    this.jdbc = jdbc;
    this.tx = tx;
    this.gateways = gateways;
    this.grace = grace;
    this.lookbackDays = lookbackDays;
  }

  /** Reconciles every finished day that has no final run yet; returns how many runs it made. */
  public int runDue() {
    LocalDate newest =
        jdbc.queryForObject(
            "SELECT ((now() - make_interval(secs => ?)) AT TIME ZONE 'UTC')::date - 1",
            LocalDate.class,
            grace.toSeconds());
    int runs = 0;
    for (int back = lookbackDays - 1; back >= 0; back--) {
      LocalDate day = newest.minusDays(back);
      for (String gateway : gateways.byName().keySet()) {
        Boolean done =
            jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM recon_runs WHERE gateway = ? AND settlement_date = ?"
                    + " AND checked_through >= ?)",
                Boolean.class,
                gateway,
                day,
                startOf(day.plusDays(1)));
        if (Boolean.TRUE.equals(done)) continue;
        try {
          run(gateway, day, grace);
          runs++;
        } catch (RuntimeException e) {
          log.warn("reconciliation of {} for {} failed; the next tick retries it", gateway, day, e);
        }
      }
    }
    return runs;
  }

  /** Reconciles one gateway and UTC day now, even if it already was. */
  public Summary run(String gateway, LocalDate date, Duration grace) {
    Instant now = jdbc.queryForObject("SELECT now()", Timestamp.class).toInstant();
    Instant cutoff = now.minus(grace);
    SettlementReport report = gateways.get(gateway).settlement(date);

    List<Booked> booked = bookedOn(gateway, date, cutoff);
    Set<String> inReport = subjects(report);
    Set<String> nearby = new HashSet<>();
    for (LocalDate day : otherDaysNeeded(booked, inReport, date, now)) {
      nearby.addAll(subjects(gateways.get(gateway).settlement(day)));
    }
    Result result =
        ReconMatcher.match(
            report.rows(),
            mentioned(gateway, report.rows()),
            booked.stream().map(Booked::movement).toList(),
            nearby,
            cutoff);

    tx.executeWithoutResult(st -> save(gateway, date, report, cutoff, result));

    Map<String, Integer> byType = new TreeMap<>();
    for (Difference d : result.differences()) byType.merge(d.kind().db(), 1, Integer::sum);
    Summary summary =
        new Summary(gateway, date, report.rows().size(), result.undecided().size(), byType);
    if (byType.isEmpty()) {
      log.info("reconciled {} for {}: {} rows, no differences", gateway, date, summary.rows());
    } else {
      log.error("RECONCILIATION DIFFERENCES at {} for {}: {}", gateway, date, byType);
    }
    return summary;
  }

  private static Set<String> subjects(SettlementReport report) {
    return report.rows().stream().map(ReconMatcher::subject).collect(Collectors.toSet());
  }

  private List<Booked> bookedOn(String gateway, LocalDate date, Instant cutoff) {
    return jdbc.query(
        MOVEMENTS
            + " WHERE booked AND completed_at >= ? AND completed_at < ? AND completed_at <= ?",
        ReconJob::booked,
        gateway,
        gateway,
        gateway,
        startOf(date),
        startOf(date.plusDays(1)),
        Timestamp.from(cutoff));
  }

  /** Our records of everything the report mentions, whatever day we learned about it. */
  private Map<String, Movement> mentioned(String gateway, List<Row> rows) {
    String ids =
        rows.stream()
            .map(r -> r.type().equals("charge") ? r.chargeId() : r.reversalId())
            .filter(ReconJob::isUuid)
            .distinct()
            .collect(Collectors.joining(",", "{", "}"));
    Map<String, Movement> out = new HashMap<>();
    jdbc.query(
            MOVEMENTS + " WHERE id = ANY (?::uuid[])",
            ReconJob::booked,
            gateway,
            gateway,
            gateway,
            ids)
        .forEach(b -> out.put(b.movement().subject(), b.movement()));
    return out;
  }

  /**
   * The gateway may have moved the money on an earlier day than we learned about it, but not before
   * we asked. So a movement missing from this day's report is looked for in every report from the
   * day it was created to the day it completed.
   */
  private static Set<LocalDate> otherDaysNeeded(
      List<Booked> booked, Set<String> inReport, LocalDate date, Instant now) {
    LocalDate today = LocalDate.ofInstant(now, ZoneOffset.UTC);
    Set<LocalDate> days = new HashSet<>();
    for (Booked b : booked) {
      if (inReport.contains(b.movement().subject())) continue;
      LocalDate last = LocalDate.ofInstant(b.completedAt().plus(CLOCK_SKEW), ZoneOffset.UTC);
      LocalDate day = LocalDate.ofInstant(b.createdAt().minus(CLOCK_SKEW), ZoneOffset.UTC);
      for (; !day.isAfter(last); day = day.plusDays(1)) {
        if (!day.equals(date) && !day.isAfter(today)) days.add(day);
      }
    }
    return days;
  }

  private void save(
      String gateway, LocalDate date, SettlementReport report, Instant cutoff, Result result) {
    String sha = sha256(report.raw());
    jdbc.update(
        "INSERT INTO settlement_files (id, gateway, settlement_date, sha256, row_count, content)"
            + " VALUES (?,?,?,?,?,?) ON CONFLICT (gateway, settlement_date, sha256) DO NOTHING",
        UuidV7Generator.generate(),
        gateway,
        date,
        sha,
        report.rows().size(),
        report.raw());
    jdbc.update(
        "INSERT INTO recon_runs (id, gateway, settlement_date, file_id, checked_through,"
            + " open_exceptions) SELECT ?, ?, ?, id, ?, ? FROM settlement_files"
            + " WHERE gateway = ? AND settlement_date = ? AND sha256 = ?",
        UuidV7Generator.generate(),
        gateway,
        date,
        Timestamp.from(cutoff),
        result.differences().size(),
        gateway,
        date,
        sha);
    for (Difference d : result.differences()) {
      jdbc.update(
          "INSERT INTO recon_exceptions (id, gateway, settlement_date, exception_type, subject,"
              + " attempt_id, details) VALUES (?,?,?,?,?,?,?::jsonb)"
              + " ON CONFLICT (gateway, settlement_date, exception_type, subject) DO UPDATE"
              + " SET details = EXCLUDED.details, last_seen_at = now(), resolved_at = NULL",
          UuidV7Generator.generate(),
          gateway,
          date,
          d.kind().db(),
          d.subject(),
          d.attemptId(),
          json(d.details()));
    }
    // now() is the same for the whole transaction, so "not touched above" means "no longer found".
    // Subjects this run could not judge stay as they were.
    jdbc.update(
        "UPDATE recon_exceptions SET resolved_at = now() WHERE gateway = ? AND settlement_date = ?"
            + " AND resolved_at IS NULL AND last_seen_at < now() AND NOT (subject = ANY (?))",
        ps -> {
          ps.setString(1, gateway);
          ps.setObject(2, date);
          ps.setArray(3, ps.getConnection().createArrayOf("text", result.undecided().toArray()));
        });
  }

  private static Booked booked(ResultSet rs, int i) throws SQLException {
    long fee = rs.getLong("fee_minor");
    Long feeOrNull = rs.wasNull() ? null : fee;
    Timestamp completed = rs.getTimestamp("completed_at");
    return new Booked(
        new Movement(
            rs.getObject("id", UUID.class),
            rs.getObject("attempt_id", UUID.class),
            rs.getBoolean("charge"),
            rs.getLong("amount_minor"),
            feeOrNull,
            rs.getString("currency"),
            rs.getString("state"),
            rs.getBoolean("booked")),
        rs.getTimestamp("created_at").toInstant(),
        completed == null ? null : completed.toInstant());
  }

  private static Timestamp startOf(LocalDate day) {
    return Timestamp.from(day.atStartOfDay(ZoneOffset.UTC).toInstant());
  }

  private static boolean isUuid(String s) {
    try {
      UUID.fromString(s);
      return s.length() == 36;
    } catch (IllegalArgumentException e) {
      return false;
    }
  }

  private static String json(Object o) {
    try {
      return JSON.writeValueAsString(o);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException(e);
    }
  }

  private static String sha256(String s) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
