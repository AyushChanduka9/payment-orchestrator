package dev.payorch.api.web;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import dev.payorch.api.auth.ApiKeyFilter;
import dev.payorch.api.payment.CreatePaymentRequest;
import dev.payorch.api.payment.CreateRefundRequest;
import dev.payorch.api.payment.PaymentService;
import dev.payorch.api.payment.PaymentService.ApiResponse;
import dev.payorch.api.payment.RefundService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class PaymentsController {
  /** Strict: unknown fields and wrong scalar types are errors, not silently accepted. */
  private static final ObjectMapper STRICT =
      new ObjectMapper()
          .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true)
          .configure(MapperFeature.ALLOW_COERCION_OF_SCALARS, false);

  /** Sorted keys, so the request hash ignores whitespace and field order. */
  private static final ObjectMapper CANONICAL =
      new ObjectMapper().configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

  private final PaymentService service;
  private final RefundService refunds;
  private final Validator validator;

  public PaymentsController(PaymentService service, RefundService refunds, Validator validator) {
    this.service = service;
    this.refunds = refunds;
    this.validator = validator;
  }

  @PostMapping("/v1/payments")
  ResponseEntity<String> create(
      HttpServletRequest http,
      @RequestHeader(value = "Idempotency-Key", required = false) String key,
      @RequestBody(required = false) byte[] raw) {
    requireKey(key);
    // Validate BEFORE claiming the key: a malformed request must not use up the merchant's key.
    JsonNode tree = parse(raw);
    CreatePaymentRequest request = bind(tree, CreatePaymentRequest.class);
    return respond(service.create(merchant(http), key, hash(tree), request));
  }

  @PostMapping("/v1/payments/{id}/refunds")
  ResponseEntity<String> refund(
      HttpServletRequest http,
      @PathVariable String id,
      @RequestHeader(value = "Idempotency-Key", required = false) String key,
      @RequestBody(required = false) byte[] raw) {
    requireKey(key);
    UUID payment = paymentId(id);
    JsonNode tree = parse(raw);
    CreateRefundRequest request = bind(tree, CreateRefundRequest.class);
    // The payment is part of the request: the same key and body for another payment is a reuse.
    String hash = "refund:" + payment + ":" + hash(tree);
    return respond(refunds.create(merchant(http), payment, key, hash, request.amountMinor()));
  }

  private static void requireKey(String key) {
    if (key == null || key.isBlank() || key.length() > 255) {
      throw new ApiException(
          400, "missing_idempotency_key", "send an Idempotency-Key header (1-255 characters)");
    }
  }

  private static ResponseEntity<String> respond(ApiResponse r) {
    ResponseEntity.BodyBuilder b =
        ResponseEntity.status(r.status()).contentType(MediaType.APPLICATION_JSON);
    if (r.replayed()) b.header("Idempotent-Replayed", "true");
    return b.body(r.body());
  }

  @GetMapping("/v1/payments/{id}")
  ResponseEntity<String> get(HttpServletRequest http, @PathVariable String id) {
    return found(service.read(merchant(http), paymentId(id)));
  }

  /** Explains the routing: every candidate, its numbers, and why the winner won, per attempt. */
  @GetMapping("/v1/payments/{id}/decision")
  ResponseEntity<String> decision(HttpServletRequest http, @PathVariable String id) {
    return found(service.decisions(merchant(http), paymentId(id)));
  }

  private static UUID merchant(HttpServletRequest http) {
    return (UUID) http.getAttribute(ApiKeyFilter.MERCHANT_ATTRIBUTE);
  }

  private static UUID paymentId(String id) {
    try {
      return UUID.fromString(id);
    } catch (IllegalArgumentException e) {
      throw new ApiException(404, "not_found", "no such payment");
    }
  }

  /** Another merchant's payment looks exactly like one that does not exist. */
  private static ResponseEntity<String> found(Optional<String> body) {
    return body.map(b -> ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(b))
        .orElseThrow(() -> new ApiException(404, "not_found", "no such payment"));
  }

  private static JsonNode parse(byte[] raw) {
    try {
      JsonNode n = raw == null ? null : STRICT.readTree(raw);
      if (n == null || !n.isObject())
        throw new ApiException(400, "validation_error", "body must be a JSON object");
      return n;
    } catch (java.io.IOException e) {
      throw new ApiException(400, "validation_error", "body is not valid JSON");
    }
  }

  private <T> T bind(JsonNode tree, Class<T> type) {
    T req;
    try {
      req = STRICT.treeToValue(tree, type);
    } catch (java.io.IOException e) {
      throw new ApiException(
          400,
          "validation_error",
          "invalid request body",
          Map.of("reason", String.valueOf(e.getMessage()).split("\n")[0]));
    }
    Map<String, Object> problems = new LinkedHashMap<>();
    for (ConstraintViolation<T> v : validator.validate(req)) {
      problems.put(v.getPropertyPath().toString(), v.getMessage());
    }
    if (!problems.isEmpty()) {
      throw new ApiException(400, "validation_error", "invalid request body", problems);
    }
    return req;
  }

  private static String hash(JsonNode tree) {
    try {
      Object plain = CANONICAL.treeToValue(tree, Object.class);
      byte[] canon = CANONICAL.writeValueAsBytes(plain);
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canon));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }
}
