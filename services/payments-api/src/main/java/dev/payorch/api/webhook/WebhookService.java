package dev.payorch.api.webhook;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.payorch.api.web.ApiException;
import dev.payorch.core.AttemptOutcome;
import dev.payorch.core.PaymentState;
import dev.payorch.engine.ApplyResult;
import dev.payorch.engine.OutcomeApplier;
import dev.payorch.engine.OutcomeReport;
import dev.payorch.engine.PaymentDriver;
import dev.payorch.observability.LogContext;
import dev.payorch.observability.TraceSpan;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Inbound gateway webhooks. Order of operations matters:
 *
 * <ol>
 *   <li>Verify the signature over the RAW bytes, in constant time, BEFORE touching the database. If
 *       we stored unverified events, a forger could occupy a real event's (gateway, event_id) slot
 *       and make us ignore the genuine delivery as a "duplicate".
 *   <li>One transaction: insert the event ({@code ON CONFLICT DO NOTHING} is the dedupe), apply it
 *       through the same {@link OutcomeApplier} the HTTP path uses, record the result. If anything
 *       fails the whole transaction rolls back (the event row too), we answer 5xx, and the
 *       gateway's retry gets a clean second chance.
 * </ol>
 */
public class WebhookService {
  private static final Logger log = LoggerFactory.getLogger(WebhookService.class);
  private static final ObjectMapper JSON = new ObjectMapper();

  private final Map<String, String> secrets;
  private final JdbcTemplate jdbc;
  private final TransactionTemplate tx;
  private final OutcomeApplier applier;
  private final PaymentDriver driver;
  private final long budgetMs;

  public WebhookService(
      Map<String, String> secrets,
      JdbcTemplate jdbc,
      TransactionTemplate tx,
      OutcomeApplier applier,
      PaymentDriver driver,
      long budgetMs) {
    this.secrets = secrets;
    this.jdbc = jdbc;
    this.tx = tx;
    this.applier = applier;
    this.driver = driver;
    this.budgetMs = budgetMs;
  }

  private record Processed(
      String result, UUID paymentId, UUID attemptId, PaymentState state, String traceparent) {
    Processed(String result, UUID paymentId, PaymentState state) {
      this(result, paymentId, null, state, null);
    }
  }

  /** Returns the result label, or throws ApiException for 401/404/400. */
  public String handle(String gateway, byte[] raw, String signatureHeader) {
    String secret = secrets.get(gateway);
    if (secret == null) throw new ApiException(404, "unknown_gateway", "no such gateway");
    if (!validSignature(secret, raw, signatureHeader)) {
      log.warn("rejected webhook with invalid signature from gateway={}", gateway);
      throw new ApiException(401, "invalid_signature", "signature check failed");
    }
    JsonNode event = parse(raw);
    String eventId = text(event, "event_id");
    String type = text(event, "type");
    if (eventId == null || type == null) {
      throw new ApiException(400, "validation_error", "event_id and type are required");
    }
    String payload = new String(raw, StandardCharsets.UTF_8);

    Processed done =
        tx.execute(st -> {
          int inserted =
              jdbc.update(
                  "INSERT INTO inbound_webhook_events (gateway, event_id, event_type, raw_payload, received_at)"
                      + " VALUES (?,?,?,?, now()) ON CONFLICT (gateway, event_id) DO NOTHING",
                  gateway,
                  eventId,
                  type,
                  payload);
          if (inserted == 0) return new Processed("duplicate_event", null, null);
          Processed p = process(gateway, type, event.path("data"));
          jdbc.update(
              "UPDATE inbound_webhook_events SET processed_at = now(), result = ?, attempt_id = ? WHERE gateway = ? AND event_id = ?",
              p.result(),
              p.attemptId(),
              gateway,
              eventId);
          return p;
        });

    // If the event sent a payment back to routing, someone has to keep driving it. (Phase 4 moves
    // this to a worker; in Phase 3 the only possible next step is "nothing left to try".)
    if (done.state() == PaymentState.ROUTING && done.paymentId() != null) {
      try (TraceSpan span = TraceSpan.resume(done.traceparent(), "continue after webhook")) {
        driver.drive(done.paymentId(), budgetMs);
      } catch (RuntimeException e) {
        log.warn("could not continue payment {} after webhook", done.paymentId(), e);
      }
    }
    return done.result();
  }

  private Processed process(String gateway, String type, JsonNode data) {
    AttemptOutcome outcome =
        switch (type) {
          case "charge.succeeded" -> AttemptOutcome.SUCCEEDED;
          case "charge.declined" -> AttemptOutcome.DECLINED;
          case "charge.failed" -> AttemptOutcome.FAILED;
          default -> null;
        };
    if (outcome == null) {
      boolean known = type.startsWith("refund.") || type.startsWith("void.");
      return new Processed(
          known ? "ignored" : "unsupported_type",
          null,
          null); // the worker's own call settles these
    }
    UUID attemptId = uuid(text(data, "id"));
    if (attemptId == null) return new Processed("unknown_attempt", null, null);

    List<Map<String, Object>> rows =
        jdbc.queryForList(
            "SELECT a.gateway, a.traceparent, p.id AS payment_id, p.amount_minor, p.currency"
                + " FROM payment_attempts a JOIN payments p ON p.id = a.payment_id WHERE a.id = ?",
            attemptId);
    if (rows.isEmpty() || !gateway.equals(rows.get(0).get("gateway"))) {
      return new Processed("unknown_attempt", null, null);
    }
    Map<String, Object> row = rows.get(0);
    UUID paymentId = (UUID) row.get("payment_id");
    if (data.path("amount_minor").asLong(-1) != ((Number) row.get("amount_minor")).longValue()
        || !row.get("currency").equals(text(data, "currency"))) {
      log.error(
          "webhook amount mismatch for attempt={} (event says {} {})",
          attemptId,
          data.path("amount_minor"),
          data.path("currency"));
      return new Processed("amount_mismatch", paymentId, attemptId, null, null);
    }

    OutcomeReport report =
        new OutcomeReport(
            outcome,
            text(data, "gateway_ref"),
            data.hasNonNull("fee_minor") ? data.get("fee_minor").asLong() : null,
            text(data, "code"),
            "webhook");
    String traceparent = (String) row.get("traceparent");
    ApplyResult r;
    try (TraceSpan span = TraceSpan.resume(traceparent, "webhook applied").tag("event_type", type);
        LogContext ignored = LogContext.forAttempt(paymentId, attemptId)) {
      r = applier.applyAttemptOutcome(attemptId, report);
      span.tag("result", r.kind().name().toLowerCase(java.util.Locale.ROOT));
    }
    String label =
        switch (r.kind()) {
          case APPLIED -> "applied";
          case DUPLICATE -> "duplicate";
          case DOUBTED -> "doubted";
          case CONFLICT -> "conflict";
          case LATE_SUCCESS -> "late_success";
          case UNKNOWN_ATTEMPT -> "unknown_attempt";
        };
    return new Processed(label, paymentId, attemptId, r.paymentState(), traceparent);
  }

  static boolean validSignature(String secret, byte[] raw, String header) {
    if (header == null || !header.startsWith("sha256=")) return false;
    byte[] provided;
    try {
      provided = HexFormat.of().parseHex(header.substring(7));
    } catch (IllegalArgumentException e) {
      return false;
    }
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
      // MessageDigest.isEqual does not stop at the first differing byte, so timing leaks nothing.
      return MessageDigest.isEqual(mac.doFinal(raw), provided);
    } catch (NoSuchAlgorithmException | InvalidKeyException e) {
      throw new IllegalStateException(e);
    }
  }

  private static JsonNode parse(byte[] raw) {
    try {
      JsonNode n = JSON.readTree(raw);
      if (n == null || !n.isObject())
        throw new ApiException(400, "validation_error", "body must be a JSON object");
      return n;
    } catch (java.io.IOException e) {
      throw new ApiException(400, "validation_error", "body is not valid JSON");
    }
  }

  private static String text(JsonNode n, String field) {
    JsonNode v = n.get(field);
    return v != null && v.isTextual() && !v.asText().isBlank() ? v.asText() : null;
  }

  private static UUID uuid(String s) {
    try {
      return s == null ? null : UUID.fromString(s);
    } catch (IllegalArgumentException e) {
      return null;
    }
  }
}
