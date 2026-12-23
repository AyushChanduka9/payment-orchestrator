package dev.payorch.engine;

import dev.payorch.core.FinalityPolicy;
import dev.payorch.core.FinalityPolicy.Evidence;
import dev.payorch.core.FinalityPolicy.Wait;
import dev.payorch.engine.FailoverWaitConfig.Mode;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Remembers every "not charged" and whether the gateway kept its word, and decides from that how
 * long the next one must stand (D-079).
 *
 * <p>While we doubt a "no" the attempt simply stays {@code unknown}, exactly as after a timeout. So
 * everything that protects a payment with an unknown outcome also protects this one.
 *
 * <p>The methods without "evidence" in their name must run in the transaction that holds the lock
 * on the payment.
 */
public class RefusalBook {
  private static final Logger log = LoggerFactory.getLogger(RefusalBook.class);

  /** Older refusals say little about how a gateway behaves now. */
  private static final Duration MEMORY = Duration.ofDays(7);

  private static final int RECENT = 200;

  /** Time left for the last question after the wait, before the payment goes to a human. */
  private static final int ROOM_FOR_LAST_QUESTION = 15;

  private final JdbcTemplate jdbc;
  private final FailoverWaitConfig config;
  private final EngineMetrics metrics;

  private volatile Map<String, Evidence> evidence = Map.of();
  private volatile long evidenceReadAt = Long.MIN_VALUE;

  public RefusalBook(JdbcTemplate jdbc, FailoverWaitConfig config, EngineMetrics metrics) {
    this.jdbc = jdbc;
    this.config = config;
    this.metrics = metrics;
  }

  public FailoverWaitConfig config() {
    return config;
  }

  private record Entry(double age, int waitFor, Integer question, boolean believed) {}

  private Entry find(UUID attemptId) {
    return jdbc
        .query(
            "SELECT extract(epoch FROM now() - said_no_at) AS age, wait_seconds, next_question,"
                + " believed_at IS NOT NULL AS believed FROM gateway_refusals WHERE attempt_id = ?",
            (rs, i) ->
                new Entry(
                    rs.getDouble("age"),
                    rs.getInt("wait_seconds"),
                    rs.getObject("next_question", Integer.class),
                    rs.getBoolean("believed")),
            attemptId)
        .stream()
        .findFirst()
        .orElse(null);
  }

  /**
   * A gateway says "not charged" about an attempt that is still open. Returns true if the payment
   * may go elsewhere now. False: not yet; {@link #scheduleQuestion} says when to ask again.
   */
  boolean believe(UUID attemptId, String gateway, UUID merchantId, OutcomeReport report) {
    if (config.mode() == Mode.OFF || report.refusal() == OutcomeReport.Refusal.NOT_ACCEPTED) {
      return true;
    }
    Entry known = find(attemptId);
    if (known == null) {
      Wait wait = decide(gateway, report.refusal(), merchantId);
      jdbc.update(
          "INSERT INTO gateway_refusals (attempt_id, gateway, kind, said_no_at, wait_seconds,"
              + " wait_reason, seen_refusals, seen_missed, risk_bound, risk_limit)"
              + " VALUES (?,?,?, now(), ?,?,?,?,?,?)",
          attemptId,
          gateway,
          report.refusal().db(),
          wait.seconds(),
          config.mode() == Mode.FIXED ? "fixed" : wait.reason().name().toLowerCase(),
          wait.refusals(),
          wait.missed(),
          wait.bound(),
          wait.limit());
      metrics.failoverWait(gateway, wait.seconds());
      known = new Entry(0, wait.seconds(), null, false);
    }
    // A second "no" does not shorten the wait, and one that was sent before the wait was over does
    // not end it: only the answer to a question asked afterwards does.
    boolean stoodLongEnough =
        known.waitFor() == 0 || (known.age() >= known.waitFor() && report.answersAQuestion());
    if (stoodLongEnough) {
      Integer next = config.questionAfter(known.age());
      jdbc.update(
          "UPDATE gateway_refusals SET believed_at = now(), next_question = ?,"
              + " next_check_at = said_no_at + make_interval(secs => ?) WHERE attempt_id = ?",
          next,
          next,
          attemptId);
    }
    return stoodLongEnough;
  }

  /** After a "no" that we do not believe yet: when the resolver asks again. */
  void scheduleQuestion(UUID attemptId) {
    Entry e = find(attemptId);
    // Past the wait without a fresh answer: ask right away.
    Integer next =
        e.age() >= e.waitFor() ? Integer.valueOf(e.waitFor()) : config.questionAfter(e.age());
    jdbc.update(
        "UPDATE gateway_refusals SET next_question = ? WHERE attempt_id = ?", next, attemptId);
    jdbc.update(
        "UPDATE payment_attempts a SET next_check_at = r.said_no_at + make_interval(secs => ?)"
            + " FROM gateway_refusals r WHERE r.attempt_id = a.id AND a.id = ?",
        next,
        attemptId);
    jdbc.update(
        "UPDATE payments p SET resolve_deadline = GREATEST(p.resolve_deadline,"
            + " r.said_no_at + make_interval(secs => r.wait_seconds + ?))"
            + " FROM gateway_refusals r JOIN payment_attempts a ON a.id = r.attempt_id"
            + " WHERE p.id = a.payment_id AND a.id = ?",
        ROOM_FOR_LAST_QUESTION,
        attemptId);
  }

  /** The gateway charged. If it had denied that before, this is what we learn from. */
  void charged(UUID attemptId, String gateway, OutcomeReport report) {
    if (config.mode() == Mode.OFF) return;
    Entry e = find(attemptId);
    if (e == null) return;
    // An answer to the 5 s question arrives a little after 5 s, but a wait of 5 s would have asked
    // the same question. A much later answer (the worker was down) counts by its real age.
    Integer following = e.question() == null ? null : config.questionAfter(e.question());
    boolean onTime = report.answersAQuestion() && following != null && e.age() < following;
    int seenAt = onTime && e.question() > 0 ? e.question() : config.questionThatSees(e.age());
    int rows =
        jdbc.update(
            "UPDATE gateway_refusals SET charged_at = now(), charged_question = ?, stayed_no_at = NULL,"
                + " next_check_at = NULL WHERE attempt_id = ? AND charged_at IS NULL",
            seenAt,
            attemptId);
    if (rows == 1) metrics.refusalTakenBack(gateway, e.believed());
  }

  /** The follow-up job asked again after the failover, and the answer was still "no". */
  public void stillNo(UUID attemptId) {
    jdbc.update(
        "UPDATE gateway_refusals SET next_question = q.next,"
            + " next_check_at = said_no_at + make_interval(secs => q.next),"
            + " stayed_no_at = CASE WHEN q.next IS NULL THEN now() END"
            + " FROM (SELECT min(x) AS next FROM unnest(?::int[]) x,"
            + "       (SELECT extract(epoch FROM now() - said_no_at) AS age FROM gateway_refusals"
            + "         WHERE attempt_id = ?) me WHERE x > me.age) q"
            + " WHERE attempt_id = ? AND charged_at IS NULL",
        config.questions().toList().toString().replace('[', '{').replace(']', '}'),
        attemptId,
        attemptId);
  }

  private Wait decide(String gateway, OutcomeReport.Refusal kind, UUID merchantId) {
    Evidence e = currentEvidence().getOrDefault(key(gateway, kind.db()), Evidence.NONE);
    Double own =
        jdbc.queryForObject(
            "SELECT failover_risk_limit FROM merchants WHERE id = ?", Double.class, merchantId);
    double limit = own == null ? config.riskLimit() : own;
    if (config.mode() == Mode.LEARNED) return FinalityPolicy.choose(e, limit);
    int w = config.fixedWait();
    return new Wait(w, null, e.refusals(), e.missedBy(w), 1, limit);
  }

  // ---- evidence ---------------------------------------------------------------------------------

  private static String key(String gateway, String kind) {
    return gateway + ":" + kind;
  }

  private Map<String, Evidence> currentEvidence() {
    long now = System.nanoTime();
    long last = evidenceReadAt;
    if (last == Long.MIN_VALUE || now - last > config.evidenceMaxAge().toNanos()) {
      evidenceReadAt = now; // others keep using the old map while one thread reads
      evidence = readEvidence();
    }
    return evidence;
  }

  private Map<String, Evidence> readEvidence() {
    Map<String, long[]> clean = new HashMap<>();
    Map<String, TreeMap<Integer, Long>> charged = new HashMap<>();
    jdbc.query(
        "SELECT r.gateway, r.kind, r.charged_question, count(*) AS n FROM gateway_refusals r"
            + " LEFT JOIN gateway_evidence_since s USING (gateway, kind)"
            + " WHERE r.said_no_at > now() - make_interval(secs => ?)"
            + "   AND (s.since IS NULL OR r.said_no_at >= s.since)"
            + "   AND (r.stayed_no_at IS NOT NULL OR r.charged_at IS NOT NULL)"
            + " GROUP BY 1, 2, 3",
        rs -> {
          String key = key(rs.getString("gateway"), rs.getString("kind"));
          Integer question = rs.getObject("charged_question", Integer.class);
          clean.computeIfAbsent(key, k -> new long[1]);
          charged.computeIfAbsent(key, k -> new TreeMap<>());
          if (question == null) clean.get(key)[0] = rs.getLong("n");
          else charged.get(key).put(question, rs.getLong("n"));
        },
        MEMORY.toSeconds());
    Map<String, Evidence> out = new HashMap<>();
    clean.forEach((k, n) -> out.put(k, new Evidence(n[0], charged.get(k))));
    return out;
  }

  /**
   * Drops the history of every gateway that suddenly takes back far more refusals than it used to.
   * Returns how many did.
   */
  public int forgetOutdatedEvidence() {
    if (config.mode() != Mode.LEARNED) return 0;
    int changes = 0;
    List<Map<String, Object>> rows =
        jdbc.queryForList(
            "WITH counted AS ("
                + " SELECT r.*, row_number() OVER (PARTITION BY gateway, kind ORDER BY said_no_at DESC) AS age"
                + " FROM gateway_refusals r LEFT JOIN gateway_evidence_since s USING (gateway, kind)"
                + " WHERE r.said_no_at > now() - make_interval(secs => ?)"
                + "   AND (s.since IS NULL OR r.said_no_at >= s.since))"
                + " SELECT gateway, kind,"
                + "  count(*) FILTER (WHERE age <= ?) AS recent,"
                + "  count(*) FILTER (WHERE age <= ? AND charged_at IS NOT NULL) AS recent_charged,"
                + "  min(said_no_at) FILTER (WHERE age <= ?) AS recent_from,"
                + "  count(*) FILTER (WHERE age > ? AND stayed_no_at IS NOT NULL) AS before_clean,"
                + "  count(*) FILTER (WHERE age > ? AND charged_at IS NOT NULL) AS before_charged"
                + " FROM counted GROUP BY 1, 2",
            MEMORY.toSeconds(),
            RECENT,
            RECENT,
            RECENT,
            RECENT,
            RECENT);
    for (Map<String, Object> r : rows) {
      long recentCharged = (long) r.get("recent_charged");
      TreeMap<Integer, Long> before = new TreeMap<>(Map.of(1, (long) r.get("before_charged")));
      if (FinalityPolicy.changed(
          recentCharged,
          (long) r.get("recent"),
          new Evidence((long) r.get("before_clean"), before))) {
        jdbc.update(
            "INSERT INTO gateway_evidence_since (gateway, kind, since) VALUES (?,?,?)"
                + " ON CONFLICT (gateway, kind) DO UPDATE SET since = EXCLUDED.since",
            r.get("gateway"),
            r.get("kind"),
            r.get("recent_from"));
        log.warn(
            "gateway {} takes back far more refusals ({}) than before: {} of the last {}. Its history no longer counts.",
            r.get("gateway"),
            r.get("kind"),
            recentCharged,
            r.get("recent"));
        changes++;
      }
    }
    return changes;
  }

  /**
   * For the dashboard: per gateway and kind of refusal, what we know and how long we would wait.
   */
  public List<Map<String, Object>> evidenceView() {
    Map<String, Evidence> now = readEvidence();
    return now.keySet().stream()
        .sorted()
        .map(k -> {
          Evidence e = now.get(k);
          Wait w = FinalityPolicy.choose(e, config.riskLimit());
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("gateway", k.substring(0, k.indexOf(':')));
          m.put("kind", k.substring(k.indexOf(':') + 1));
          m.put("refusals", e.refusals());
          m.put("taken_back", e.charged());
          m.put("learned_wait_seconds", w.seconds());
          m.put("reason", w.reason().name().toLowerCase());
          m.put("missed_after_wait", w.missed());
          m.put("risk_bound", w.bound());
          return m;
        })
        .toList();
  }
}
