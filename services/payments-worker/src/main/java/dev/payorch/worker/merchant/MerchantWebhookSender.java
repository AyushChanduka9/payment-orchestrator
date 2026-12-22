package dev.payorch.worker.merchant;

import dev.payorch.core.Backoff;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Sends stored webhooks. Claim with a lease, call with no transaction open, record the result: the
 * same shape as every other job here. A merchant can receive an event twice (we crashed after it
 * answered), always with the same id and the same body.
 *
 * <p>The signature covers the time of sending, so a merchant can refuse old messages that somebody
 * recorded and sends again.
 */
public class MerchantWebhookSender {
  private static final Logger log = LoggerFactory.getLogger(MerchantWebhookSender.class);
  private static final long RETRY_BASE_MS = 5_000;
  private static final long RETRY_CAP_MS = 3_600_000;

  private record Due(UUID event, String url, String secret, String body, int tries) {}

  private final JdbcTemplate jdbc;
  private final boolean allowHttp;
  private final Duration timeout;
  private final Duration lease;
  private final int maxTries;
  private final int batchSize;
  private final Random random = new Random();
  private final HttpClient http;

  /**
   * @param allowHttp for local work only; a real merchant's URL must be https
   * @param timeout for the whole call
   * @param lease longer than {@code timeout}: after it, a claimed webhook may be tried by another
   *     worker
   * @param maxTries then the webhook is {@code dead} and somebody has to look at it
   */
  public MerchantWebhookSender(
      JdbcTemplate jdbc,
      boolean allowHttp,
      Duration timeout,
      Duration lease,
      int maxTries,
      int batchSize) {
    this.jdbc = jdbc;
    this.allowHttp = allowHttp;
    this.timeout = timeout;
    this.lease = lease;
    this.maxTries = maxTries;
    this.batchSize = batchSize;
    this.http =
        HttpClient.newBuilder()
            .connectTimeout(timeout)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
  }

  /** Tries every due webhook once, side by side; returns how many. */
  public int runOnce() {
    List<Due> due = claim();
    // One slow merchant delays only itself.
    try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
      due.forEach(d -> pool.submit(() -> deliver(d)));
    }
    return due.size();
  }

  private List<Due> claim() {
    return jdbc.query(
        "UPDATE merchant_webhooks w SET tries = tries + 1, next_try_at = now() + make_interval(secs => ?)"
            + " FROM merchants m WHERE m.id = w.merchant_id AND w.event_id IN"
            + " (SELECT event_id FROM merchant_webhooks WHERE state = 'pending' AND next_try_at <= now()"
            + " ORDER BY next_try_at LIMIT ? FOR UPDATE SKIP LOCKED)"
            + " RETURNING w.event_id, m.webhook_url, m.webhook_signing_secret, w.body, w.tries",
        (rs, i) ->
            new Due(
                rs.getObject(1, UUID.class),
                rs.getString(2),
                rs.getString(3),
                rs.getString(4),
                rs.getInt(5)),
        lease.toMillis() / 1000.0,
        batchSize);
  }

  private void deliver(Due d) {
    try {
      if (d.url() == null || !(d.url().startsWith("https://") || allowHttp)) {
        giveUp(d, "the merchant's URL is not https");
        return;
      }
      String error = send(d);
      if (error == null) {
        jdbc.update(
            "UPDATE merchant_webhooks SET state = 'delivered', delivered_at = now(), last_error = NULL"
                + " WHERE event_id = ? AND state = 'pending'",
            d.event());
      } else if (d.tries() >= maxTries) {
        giveUp(d, error);
      } else {
        long delay =
            Math.max(
                RETRY_BASE_MS, Backoff.delayMs(d.tries(), RETRY_BASE_MS, RETRY_CAP_MS, random));
        jdbc.update(
            "UPDATE merchant_webhooks SET next_try_at = now() + make_interval(secs => ?), last_error = ?"
                + " WHERE event_id = ? AND state = 'pending'",
            delay / 1000.0,
            error,
            d.event());
      }
    } catch (RuntimeException e) {
      log.warn("webhook {} failed unexpectedly; the claim lease will retry it", d.event(), e);
    }
  }

  /** Null if the merchant confirmed it, otherwise what went wrong. */
  private String send(Due d) {
    try {
      long time = System.currentTimeMillis() / 1000;
      HttpRequest request =
          HttpRequest.newBuilder(URI.create(d.url()))
              .timeout(timeout)
              .header("Content-Type", "application/json")
              .header("X-Payorch-Event-Id", d.event().toString())
              .header(
                  "X-Payorch-Signature",
                  "t=" + time + ",v1=" + hmac(d.secret(), time + "." + d.body()))
              .POST(HttpRequest.BodyPublishers.ofString(d.body()))
              .build();
      // The answer's text is not read: it is not ours, and it could be endless.
      int status = http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
      return status / 100 == 2 ? null : "HTTP " + status;
    } catch (IOException e) {
      return e.getClass().getSimpleName();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return "interrupted";
    } catch (IllegalArgumentException e) {
      return "the merchant's URL is not valid";
    }
  }

  private void giveUp(Due d, String why) {
    jdbc.update(
        "UPDATE merchant_webhooks SET state = 'dead', last_error = ? WHERE event_id = ? AND state = 'pending'",
        why,
        d.event());
    log.error("MERCHANT WEBHOOK GIVEN UP: event={} tries={} ({})", d.event(), d.tries(), why);
  }

  private static String hmac(String secret, String text) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
      return HexFormat.of().formatHex(mac.doFinal(text.getBytes(StandardCharsets.UTF_8)));
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }
}
