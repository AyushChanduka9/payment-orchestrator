package dev.payorch.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.payorch.core.GatewayResult;
import dev.payorch.core.StatusAnswer;
import dev.payorch.core.StatusReport;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

/** Talks to one simulated gateway (alpha, beta or gamma) over HTTP. */
public final class SimulatedGatewayClient implements GatewayClient {
  private static final ObjectMapper JSON = new ObjectMapper();

  private final String name;
  private final RestClient http;

  /**
   * @param baseUrl e.g. http://simulator:4000/gateways/alpha
   * @param connectTimeout and @param readTimeout are explicit on purpose: a gateway call must never
   *     be able to hang a payment.
   */
  public SimulatedGatewayClient(
      String name, String baseUrl, Duration connectTimeout, Duration readTimeout) {
    this.name = name;
    HttpClient client =
        HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(connectTimeout)
            .build();
    JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(client);
    factory.setReadTimeout(readTimeout);
    this.http = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
  }

  @Override
  public String name() {
    return name;
  }

  @Override
  public GatewayResult charge(ChargeCommand c) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("amount_minor", c.amount().minor());
    body.put("currency", c.amount().currency());
    body.put("method", c.method().db());
    body.put("instrument", c.instrument());
    body.put("reference", c.reference());
    try {
      String json = JSON.writeValueAsString(body);
      Raw raw =
          http.post()
              .uri("/charges")
              .header("Idempotency-Key", c.attemptId().toString())
              .contentType(MediaType.APPLICATION_JSON)
              .body(json)
              .exchange(
                  (request, response) ->
                      new Raw(
                          response.getStatusCode().value(),
                          new String(response.getBody().readAllBytes(), StandardCharsets.UTF_8)),
                  false);
      return ResponseClassifier.classify(raw.status(), raw.body());
    } catch (Exception e) {
      // Timeout, connection reset, malformed response, anything: we do not know what happened.
      return new GatewayResult.Unknown(e.getClass().getSimpleName());
    }
  }

  @Override
  public StatusReport status(UUID attemptId) {
    try {
      Raw raw =
          http.get()
              .uri("/charges/{id}", attemptId.toString())
              .exchange((rq, rs) -> new Raw(rs.getStatusCode().value(), read(rs)), false);
      return ResponseClassifier.statusReport(raw.status(), raw.body());
    } catch (Exception e) {
      return StatusReport.of(StatusAnswer.UNAVAILABLE);
    }
  }

  @Override
  public SettlementReport settlement(LocalDate date) {
    Raw raw =
        http.get()
            .uri("/settlements?date={d}", date.toString())
            .exchange((rq, rs) -> new Raw(rs.getStatusCode().value(), read(rs)), false);
    if (raw.status() != 200) {
      throw new IllegalStateException(name + " settlement report: HTTP " + raw.status());
    }
    return SettlementReport.parse(raw.body());
  }

  @Override
  public ReversalResult refund(ReversalCommand c) {
    return reverse(
        "/refunds",
        c,
        Map.of("charge_id", c.chargeId().toString(), "amount_minor", c.amountMinor()));
  }

  @Override
  public ReversalResult voidCharge(ReversalCommand c) {
    return reverse("/voids", c, Map.of("charge_id", c.chargeId().toString()));
  }

  private ReversalResult reverse(String path, ReversalCommand c, Map<String, Object> body) {
    try {
      Raw raw =
          http.post()
              .uri(path)
              .header("Idempotency-Key", c.reversalId().toString())
              .contentType(MediaType.APPLICATION_JSON)
              .body(JSON.writeValueAsString(body))
              .exchange((rq, rs) -> new Raw(rs.getStatusCode().value(), read(rs)), false);
      return ResponseClassifier.classifyReversal(raw.status(), raw.body());
    } catch (Exception e) {
      return new ReversalResult.Unknown(e.getClass().getSimpleName() + ": " + e.getMessage());
    }
  }

  private static String read(org.springframework.http.client.ClientHttpResponse rs)
      throws java.io.IOException {
    return new String(rs.getBody().readAllBytes(), StandardCharsets.UTF_8);
  }

  private record Raw(int status, String body) {}
}
