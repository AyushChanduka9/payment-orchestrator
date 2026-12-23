package dev.payorch.api.admin;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.payorch.api.admin.RoutingAdmin.GatewayChange;
import dev.payorch.api.web.ApiException;
import dev.payorch.core.PaymentMethod;
import dev.payorch.core.PaymentState;
import dev.payorch.engine.RefusalBook;
import dev.payorch.routing.RoutingStrategy;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Operator routes; {@code AdminKeyFilter} has already checked the key. */
@RestController
public class AdminController {
  private static final ObjectMapper STRICT =
      new ObjectMapper()
          .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true)
          .configure(MapperFeature.ALLOW_COERCION_OF_SCALARS, false);

  private record StrategyBody(String strategy) {}

  private record GatewayBody(
      String method, Boolean enabled, Integer fee_bps, Long fee_fixed_minor) {}

  private final RoutingAdmin routing;
  private final PaymentExplorer explorer;
  private final RefusalBook refusals;

  public AdminController(RoutingAdmin routing, PaymentExplorer explorer, RefusalBook refusals) {
    this.refusals = refusals;
    this.routing = routing;
    this.explorer = explorer;
  }

  @GetMapping("/v1/routing/stats")
  Map<String, Object> stats() {
    return routing.stats();
  }

  /** How far each gateway's "not charged" can be trusted, learned from what it did afterwards. */
  @GetMapping("/v1/routing/refusals")
  Map<String, Object> refusals() {
    return Map.of(
        "mode",
        refusals.config().mode().name().toLowerCase(java.util.Locale.ROOT),
        "fixed_wait_seconds",
        refusals.config().fixedWait(),
        "risk_limit",
        refusals.config().riskLimit(),
        "gateways",
        refusals.evidenceView());
  }

  @PutMapping("/v1/routing/strategy")
  Map<String, Object> strategy(@RequestBody(required = false) byte[] raw) {
    StrategyBody b = read(raw, StrategyBody.class);
    RoutingStrategy to = oneOf("strategy", b.strategy(), RoutingStrategy::fromConfig);
    if (to == null) throw invalid("strategy is required");
    routing.switchStrategy(to);
    return Map.of("strategy", to.db());
  }

  @PutMapping("/v1/gateways/{gateway}")
  Map<String, Object> gateway(
      @PathVariable String gateway, @RequestBody(required = false) byte[] raw) {
    GatewayBody b = read(raw, GatewayBody.class);
    boolean fees = b.fee_bps() != null || b.fee_fixed_minor() != null;
    if (b.enabled() == null && !fees) {
      throw invalid("send at least one of enabled, fee_bps, fee_fixed_minor");
    }
    if (fees && b.method() == null) throw invalid("fees differ per method: send method too");
    if (b.fee_bps() != null && (b.fee_bps() < 0 || b.fee_bps() > 10_000)) {
      throw invalid("fee_bps must be between 0 and 10000");
    }
    if (b.fee_fixed_minor() != null && b.fee_fixed_minor() < 0) {
      throw invalid("fee_fixed_minor must not be negative");
    }
    PaymentMethod method = oneOf("method", b.method(), PaymentMethod::fromDb);
    routing.change(
        gateway, new GatewayChange(method, b.enabled(), b.fee_bps(), b.fee_fixed_minor()));
    return Map.of("gateway", gateway, "applied", true);
  }

  @GetMapping("/internal/payments")
  Map<String, Object> search(
      @RequestParam(required = false) String query,
      @RequestParam(required = false) String state,
      @RequestParam(defaultValue = "50") String limit) {
    String q = query == null || query.isBlank() ? null : query.trim();
    PaymentState s =
        oneOf("state", state == null || state.isBlank() ? null : state, PaymentState::fromDb);
    Integer n = oneOf("limit", limit, Integer::valueOf);
    if (n < 1 || n > 200) throw invalid("limit must be between 1 and 200");
    List<Map<String, Object>> found = explorer.search(q, s == null ? null : s.db(), n);
    return Map.of("payments", found);
  }

  @GetMapping("/internal/payments/{id}")
  Map<String, Object> story(@PathVariable String id) {
    UUID payment;
    try {
      payment = UUID.fromString(id);
    } catch (IllegalArgumentException e) {
      throw new ApiException(404, "not_found", "no such payment");
    }
    return explorer
        .story(payment)
        .orElseThrow(() -> new ApiException(404, "not_found", "no such payment"));
  }

  @GetMapping("/internal/exceptions")
  Map<String, Object> exceptions() {
    return explorer.exceptions();
  }

  private static <T> T oneOf(String field, String value, Function<String, T> parse) {
    if (value == null) return null;
    try {
      return parse.apply(value);
    } catch (RuntimeException e) {
      throw invalid("unknown " + field);
    }
  }

  private static <T> T read(byte[] raw, Class<T> type) {
    try {
      JsonNode n = raw == null ? null : STRICT.readTree(raw);
      if (n == null || !n.isObject()) throw invalid("body must be a JSON object");
      return STRICT.treeToValue(n, type);
    } catch (java.io.IOException e) {
      throw invalid("invalid request body: " + String.valueOf(e.getMessage()).split("\n")[0]);
    }
  }

  private static ApiException invalid(String message) {
    return new ApiException(400, "validation_error", message);
  }
}
