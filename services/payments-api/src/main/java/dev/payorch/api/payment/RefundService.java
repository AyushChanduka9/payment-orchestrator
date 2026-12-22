package dev.payorch.api.payment;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.payorch.api.idempotency.IdempotencyRepository;
import dev.payorch.api.idempotency.IdempotencyRepository.KeyRow;
import dev.payorch.api.payment.PaymentService.ApiResponse;
import dev.payorch.api.web.ApiException;
import dev.payorch.engine.PaymentRepository;
import dev.payorch.engine.RefundRepository;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Accepts refunds. Simpler than creating a payment: no gateway is called here (the worker does
 * that), so claiming the key, reserving the money and storing the response fit in ONE transaction.
 * A key is therefore never left half done, and a refused request leaves no trace.
 */
public class RefundService {
  private static final ObjectMapper JSON = new ObjectMapper();

  private final TransactionTemplate tx;
  private final JdbcTemplate jdbc;
  private final PaymentRepository payments;
  private final RefundRepository refunds;
  private final IdempotencyRepository keys;

  public RefundService(
      TransactionTemplate tx,
      JdbcTemplate jdbc,
      PaymentRepository payments,
      IdempotencyRepository keys) {
    this.tx = tx;
    this.jdbc = jdbc;
    this.payments = payments;
    this.refunds = new RefundRepository(jdbc);
    this.keys = keys;
  }

  public ApiResponse create(
      UUID merchantId, UUID paymentId, String key, String requestHash, long amountMinor) {
    payments
        .find(paymentId)
        .filter(p -> p.merchantId().equals(merchantId))
        .orElseThrow(() -> new ApiException(404, "not_found", "no such payment"));

    for (int round = 0; round < 3; round++) {
      Optional<ApiResponse> created =
          tx.execute(st -> {
            // Waits here if the same key is being used right now, then sees its result.
            if (!keys.tryInsert(merchantId, key, requestHash, paymentId)) {
              return Optional.<ApiResponse>empty();
            }
            ApiResponse r = reserve(paymentId, amountMinor); // throws = everything undone
            keys.complete(merchantId, key, r.status(), r.body());
            return Optional.of(r);
          });
      if (created.isPresent()) return created.get();

      Optional<KeyRow> existing = keys.find(merchantId, key);
      if (existing.isEmpty()) {
        keys.deleteIfExpired(merchantId, key);
        continue;
      }
      KeyRow row = existing.get();
      if (!row.requestHash().equals(requestHash)) {
        throw new ApiException(
            422,
            "idempotency_key_reused",
            "this Idempotency-Key was already used with a different request");
      }
      return new ApiResponse(row.responseStatus(), row.responseBody(), true);
    }
    throw new ApiException(
        409, "request_in_progress", "could not claim the Idempotency-Key; retry");
  }

  private ApiResponse reserve(UUID paymentId, long amountMinor) {
    UUID id = refunds.request(paymentId, amountMinor).orElseThrow(() -> refused(paymentId));
    List<Map<String, Object>> all = RefundRepository.view(jdbc, paymentId);
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("payment_id", paymentId.toString());
    all.stream().filter(r -> r.get("id").equals(id.toString())).forEach(body::putAll);
    try {
      return new ApiResponse(202, JSON.writeValueAsString(body), false);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException(e);
    }
  }

  private ApiException refused(UUID paymentId) {
    Map<String, Object> p =
        jdbc.queryForMap(
            "SELECT state, amount_minor - refund_reserved_minor AS left_minor FROM payments WHERE id = ?",
            paymentId);
    if (!"captured".equals(p.get("state"))) {
      return new ApiException(
          409,
          "payment_not_refundable",
          "only a captured payment can be refunded",
          Map.of("state", p.get("state")));
    }
    return new ApiException(
        422,
        "refund_exceeds_captured",
        "refunds would add up to more than the captured amount",
        Map.of("refundable_minor", p.get("left_minor")));
  }
}
