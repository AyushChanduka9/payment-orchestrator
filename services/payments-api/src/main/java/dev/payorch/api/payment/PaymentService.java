package dev.payorch.api.payment;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.payorch.api.gateway.GatewayClients;
import dev.payorch.api.idempotency.IdempotencyRepository;
import dev.payorch.api.idempotency.IdempotencyRepository.KeyRow;
import dev.payorch.api.payment.PaymentRepository.PaymentRow;
import dev.payorch.api.web.ApiException;
import dev.payorch.core.AttemptOutcome;
import dev.payorch.core.GatewayResult;
import dev.payorch.core.Money;
import dev.payorch.core.PaymentEvent;
import dev.payorch.core.UuidV7Generator;
import dev.payorch.gateway.ChargeCommand;
import dev.payorch.observability.LogContext;
import dev.payorch.routing.Router;
import dev.payorch.routing.RoutingRequest;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Creates a payment and drives it as far as it can go. The shape that matters (D-012):
 *
 * <pre>
 *   Tx1  claim idempotency key + create payment + outbox event     (short transaction)
 *   ---  everything below runs with NO database transaction open  ---
 *   Tx2  created -> routing
 *   Tx3  insert attempt (pending) + routing -> attempt_pending
 *        call the gateway (slow, may hang)
 *   Tx4  applyAttemptOutcome
 *   Tx5  store the response on the key
 * </pre>
 *
 * A DB transaction is never held across the gateway call: a slow gateway must not pin connections
 * or locks. The price is that a crash can leave the work half done, so every step is re-entrant and
 * the lease on the key lets a later retry finish (or safely park) the payment.
 */
public class PaymentService {
  private static final Logger log = LoggerFactory.getLogger(PaymentService.class);
  private static final ObjectMapper JSON = new ObjectMapper();

  public record ApiResponse(int status, String body, boolean replayed) {}

  private final TransactionTemplate tx;
  private final PaymentRepository payments;
  private final IdempotencyRepository keys;
  private final OutcomeApplier applier;
  private final Router router;
  private final GatewayClients gateways;
  private final org.springframework.jdbc.core.JdbcTemplate jdbc;

  public PaymentService(
      TransactionTemplate tx,
      org.springframework.jdbc.core.JdbcTemplate jdbc,
      PaymentRepository payments,
      IdempotencyRepository keys,
      OutcomeApplier applier,
      Router router,
      GatewayClients gateways) {
    this.tx = tx;
    this.jdbc = jdbc;
    this.payments = payments;
    this.keys = keys;
    this.applier = applier;
    this.router = router;
    this.gateways = gateways;
  }

  public ApiResponse create(
      UUID merchantId, String key, String requestHash, CreatePaymentRequest req) {
    for (int round = 0; round < 3; round++) {
      UUID fresh = UuidV7Generator.generate();
      Boolean claimed =
          tx.execute(st -> {
            payments.insertPayment(fresh, merchantId, req);
            if (!keys.tryInsert(merchantId, key, requestHash, fresh)) {
              st.setRollbackOnly(); // the key exists: discard the payment we just built
              return false;
            }
            OutboxWriter.write(
                jdbc,
                fresh,
                "payment.created",
                "{\"payment_id\":\"" + fresh + "\",\"state\":\"created\"}");
            return true;
          });
      if (Boolean.TRUE.equals(claimed)) {
        return finish(merchantId, key, fresh);
      }
      Optional<KeyRow> existing = keys.find(merchantId, key);
      if (existing.isEmpty()) {
        keys.deleteIfExpired(merchantId, key); // expired (or just vanished): try again
        continue;
      }
      KeyRow row = existing.get();
      if (!row.requestHash().equals(requestHash)) {
        throw new ApiException(
            422,
            "idempotency_key_reused",
            "this Idempotency-Key was already used with a different request body");
      }
      if ("completed".equals(row.status())) {
        return new ApiResponse(row.responseStatus(), row.responseBody(), true);
      }
      if (row.leaseActive() || !keys.takeOver(merchantId, key, row.lockedUntil())) {
        throw new ApiException(
            409,
            "request_in_progress",
            "a request with this Idempotency-Key is still being processed; retry shortly");
      }
      log.warn("took over idempotency key after lease expiry: payment={}", row.paymentId());
      return finish(merchantId, key, row.paymentId());
    }
    throw new ApiException(
        409, "request_in_progress", "could not claim the Idempotency-Key; retry");
  }

  private ApiResponse finish(UUID merchantId, String key, UUID paymentId) {
    try (LogContext ignored = LogContext.forPayment(paymentId)) {
      drive(paymentId);
      ApiResponse response = respond(paymentId);
      keys.complete(merchantId, key, response.status(), response.body());
      return response;
    }
  }

  /** Moves the payment forward until it is settled, parked in resolving, or finished. */
  public void drive(UUID paymentId) {
    for (int step = 0; step < 10; step++) {
      PaymentRow p = payments.find(paymentId).orElseThrow();
      switch (p.state()) {
        case CREATED ->
            tx.executeWithoutResult(s -> payments.transition(p, PaymentEvent.ACCEPTED, null));
        case ROUTING -> route(p);
        case ATTEMPT_PENDING -> {
          // We are here only after a crash mid-attempt (a live request finishes its own attempt).
          // We do not know whether the gateway charged, so we must NOT call it again blindly.
          UUID attempt = payments.activeAttempt(paymentId).orElseThrow();
          applier.applyAttemptOutcome(
              attempt, OutcomeReport.of(AttemptOutcome.UNKNOWN, "recovery"));
        }
        default -> {
          return; // resolving, captured, failed, needs_review, refunded: nothing to drive
        }
      }
    }
    throw new IllegalStateException("payment did not settle in 10 steps: " + paymentId);
  }

  private void route(PaymentRow p) {
    Optional<String> gateway =
        router.choose(
            new RoutingRequest(
                p.method(), p.currency(), p.amountMinor(), payments.triedGateways(p.id())));
    if (gateway.isEmpty()) {
      tx.executeWithoutResult(
          s -> payments.transition(p, PaymentEvent.NO_GATEWAY_LEFT, "no_gateway_available"));
      return;
    }
    UUID attemptId = tx.execute(s -> payments.startAttempt(p, gateway.get()));
    try (LogContext ignored = LogContext.forAttempt(p.id(), attemptId)) {
      GatewayResult result =
          gateways
              .get(gateway.get())
              .charge(
                  new ChargeCommand(
                      attemptId,
                      Money.of(p.amountMinor(), p.currency()),
                      p.method(),
                      p.instrument(),
                      p.customerRef()));
      applier.applyAttemptOutcome(attemptId, report(result));
    }
  }

  static OutcomeReport report(GatewayResult r) {
    return switch (r) {
      case GatewayResult.Success s ->
          new OutcomeReport(AttemptOutcome.SUCCEEDED, s.gatewayRef(), s.feeMinor(), null, "api");
      case GatewayResult.Declined d ->
          new OutcomeReport(AttemptOutcome.DECLINED, null, null, d.code(), "api");
      case GatewayResult.Failed f ->
          new OutcomeReport(AttemptOutcome.FAILED, null, null, f.code(), "api");
      case GatewayResult.Unknown u ->
          new OutcomeReport(AttemptOutcome.UNKNOWN, null, null, u.reason(), "api");
    };
  }

  /** 201 for a payment that reached a verdict, 202 for one still in flight or being resolved. */
  public ApiResponse respond(UUID paymentId) {
    Map<String, Object> view = payments.view(paymentId).orElseThrow();
    String state = (String) view.get("state");
    int status =
        switch (state) {
          case "captured", "failed", "refunded" -> 201;
          default -> 202;
        };
    return new ApiResponse(status, toJson(view), false);
  }

  public Optional<String> read(UUID merchantId, UUID paymentId) {
    return payments
        .find(paymentId)
        .filter(p -> p.merchantId().equals(merchantId))
        .flatMap(p -> payments.view(paymentId))
        .map(PaymentService::toJson);
  }

  private static String toJson(Object o) {
    try {
      return JSON.writeValueAsString(o);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException(e);
    }
  }
}
