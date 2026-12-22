package dev.payorch.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.payorch.core.GatewayResult;
import dev.payorch.core.GatewayResult.Failed;
import dev.payorch.core.StatusAnswer;
import dev.payorch.core.StatusReport;

/**
 * Turns an HTTP status and body into a {@link GatewayResult}.
 *
 * <p>The principle: only EXPLICIT evidence says "not charged". A 201 we cannot parse, a 5xx, a 202
 * "pending", a status we have never seen: all {@code Unknown}, because a real gateway can charge
 * and still answer badly. Unknown leads to resolving, never to blind failover.
 */
public final class ResponseClassifier {
  private static final ObjectMapper JSON = new ObjectMapper();

  private ResponseClassifier() {}

  public static GatewayResult classify(int status, String body) {
    JsonNode json = parse(body);
    return switch (status) {
      case 201 -> success(json);
      case 402 -> new GatewayResult.Declined(text(json, "code", "declined"));
      case 429 -> new Failed(Failed.Kind.SOFT, "rate_limited");
      case 400, 401, 403 -> new Failed(Failed.Kind.CONFIG, text(json, "error.code", "bad_request"));
      default -> new GatewayResult.Unknown("http_" + status);
    };
  }

  /**
   * Maps a status-API response. A 404 only counts as NOT_FOUND if the body says so in our format; a
   * bare 404 (wrong URL, a proxy) must not be mistaken for "never charged".
   */
  public static StatusAnswer classifyStatus(int status, String body) {
    JsonNode json = parse(body);
    String s = text(json, "status", "");
    if (status == 200) {
      return switch (s) {
        case "succeeded" -> StatusAnswer.SUCCEEDED;
        case "declined" -> StatusAnswer.DECLINED;
        case "failed" -> StatusAnswer.FAILED;
        case "pending" -> StatusAnswer.PENDING;
        default -> StatusAnswer.UNAVAILABLE;
      };
    }
    if (status == 404 && s.equals("not_found")) return StatusAnswer.NOT_FOUND;
    return StatusAnswer.UNAVAILABLE;
  }

  /** {@link #classifyStatus} plus the gateway reference and fee, which the ledger needs. */
  public static StatusReport statusReport(int status, String body) {
    StatusAnswer answer = classifyStatus(status, body);
    if (answer != StatusAnswer.SUCCEEDED) return StatusReport.of(answer);
    JsonNode json = parse(body);
    return new StatusReport(
        answer,
        text(json, "gateway_ref", null),
        json.path("fee_minor").isIntegralNumber() ? json.get("fee_minor").asLong() : null);
  }

  /** Maps a refund or void response. */
  public static ReversalResult classifyReversal(int status, String body) {
    JsonNode json = parse(body);
    String code = text(json, "error.code", "");
    if (status == 201) {
      String s = text(json, "status", "");
      return s.equals("succeeded") || s.equals("voided")
          ? new ReversalResult.Done(text(json, "id", null))
          : new ReversalResult.Unknown("unparseable_" + status);
    }
    if (status == 409 && code.equals("void_window_closed"))
      return new ReversalResult.WindowClosed();
    if (status == 409 || status == 422) {
      return new ReversalResult.Rejected(code.isEmpty() ? "rejected_" + status : code);
    }
    if (status == 400) return new ReversalResult.Rejected(code.isEmpty() ? "bad_request" : code);
    return new ReversalResult.Unknown("http_" + status);
  }

  private static GatewayResult success(JsonNode json) {
    if (json == null
        || !"succeeded".equals(text(json, "status", ""))
        || !json.path("gateway_ref").isTextual()) {
      return new GatewayResult.Unknown("unparseable_success");
    }
    return new GatewayResult.Success(
        json.get("gateway_ref").asText(), json.path("fee_minor").asLong(0));
  }

  private static JsonNode parse(String body) {
    try {
      return body == null || body.isBlank() ? null : JSON.readTree(body);
    } catch (Exception e) {
      return null;
    }
  }

  private static String text(JsonNode json, String path, String fallback) {
    JsonNode node = json;
    for (String part : path.split("\\.")) {
      node = node == null ? null : node.get(part);
    }
    return node != null && node.isTextual() ? node.asText() : fallback;
  }
}
