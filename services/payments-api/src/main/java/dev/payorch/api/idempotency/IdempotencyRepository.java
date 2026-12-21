package dev.payorch.api.idempotency;

import java.sql.Timestamp;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/** SQL for the merchant idempotency keys (decision D-012). */
public class IdempotencyRepository {
  public record KeyRow(
      UUID paymentId,
      String requestHash,
      String status,
      Integer responseStatus,
      String responseBody,
      boolean leaseActive,
      Timestamp lockedUntil) {}

  private final JdbcTemplate jdbc;
  private final Duration lease;

  public IdempotencyRepository(JdbcTemplate jdbc, Duration lease) {
    this.jdbc = jdbc;
    this.lease = lease;
  }

  /** Claims the key for a new payment. False if the key already exists (nothing is written). */
  public boolean tryInsert(UUID merchantId, String key, String requestHash, UUID paymentId) {
    return jdbc.update(
            "INSERT INTO idempotency_keys (merchant_id, idempotency_key, request_hash, status, payment_id,"
                + " locked_until, created_at, expires_at)"
                + " VALUES (?,?,?,'in_progress',?, now() + make_interval(secs => ?), now(), now() + interval '24 hours')"
                + " ON CONFLICT (merchant_id, idempotency_key) DO NOTHING",
            merchantId,
            key,
            requestHash,
            paymentId,
            lease.toMillis() / 1000.0)
        == 1;
  }

  public Optional<KeyRow> find(UUID merchantId, String key) {
    return jdbc
        .query(
            "SELECT payment_id, request_hash, status, response_status, response_body,"
                + " (locked_until IS NOT NULL AND locked_until > now()) AS leased, locked_until,"
                + " (expires_at <= now()) AS expired"
                + " FROM idempotency_keys WHERE merchant_id = ? AND idempotency_key = ?",
            (rs, i) ->
                rs.getBoolean("expired")
                    ? null
                    : new KeyRow(
                        rs.getObject("payment_id", UUID.class),
                        rs.getString("request_hash"),
                        rs.getString("status"),
                        (Integer) rs.getObject("response_status"),
                        rs.getString("response_body"),
                        rs.getBoolean("leased"),
                        rs.getTimestamp("locked_until")),
            merchantId,
            key)
        .stream()
        .findFirst()
        .or(() -> Optional.empty());
  }

  /** Removes an expired key (24h) so the same key can be used again. */
  public void deleteIfExpired(UUID merchantId, String key) {
    jdbc.update(
        "DELETE FROM idempotency_keys WHERE merchant_id = ? AND idempotency_key = ? AND expires_at <= now()",
        merchantId,
        key);
  }

  /**
   * Takes over a key whose worker died. Compare-and-set on the lease value we observed: if two
   * retries race, exactly one update matches and the other gets 0 rows.
   */
  public boolean takeOver(UUID merchantId, String key, Timestamp observedLockedUntil) {
    return jdbc.update(
            "UPDATE idempotency_keys SET locked_until = now() + make_interval(secs => ?)"
                + " WHERE merchant_id = ? AND idempotency_key = ? AND status = 'in_progress'"
                + " AND locked_until = ? AND locked_until <= now()",
            lease.toMillis() / 1000.0,
            merchantId,
            key,
            observedLockedUntil)
        == 1;
  }

  public void complete(UUID merchantId, String key, int status, String body) {
    jdbc.update(
        "UPDATE idempotency_keys SET status = 'completed', response_status = ?, response_body = ?,"
            + " locked_until = NULL WHERE merchant_id = ? AND idempotency_key = ? AND status = 'in_progress'",
        status,
        body,
        merchantId,
        key);
  }
}
