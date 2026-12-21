package dev.payorch.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import dev.payorch.core.GatewayResult;
import dev.payorch.core.GatewayResult.Failed;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ResponseClassifierTest {

  @Test
  void aWellFormed201IsSuccess() {
    var r =
        ResponseClassifier.classify(
            201, "{\"status\":\"succeeded\",\"gateway_ref\":\"g_1\",\"fee_minor\":400}");
    assertThat(r).isEqualTo(new GatewayResult.Success("g_1", 400));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "not json",
        "{}",
        "{\"status\":\"succeeded\"}",
        "{\"status\":\"pending\",\"gateway_ref\":\"g\"}",
        "[1,2]"
      })
  void a201WeCannotTrustIsUnknownNotSuccess(String body) {
    assertThat(ResponseClassifier.classify(201, body)).isInstanceOf(GatewayResult.Unknown.class);
  }

  @Test
  void a402IsAHardDeclineWithItsCode() {
    assertThat(
            ResponseClassifier.classify(
                402, "{\"status\":\"declined\",\"code\":\"insufficient_funds\"}"))
        .isEqualTo(new GatewayResult.Declined("insufficient_funds"));
    assertThat(ResponseClassifier.classify(402, "garbage"))
        .isEqualTo(new GatewayResult.Declined("declined"));
  }

  @Test
  void rateLimitIsASoftDefiniteFailure() {
    assertThat(ResponseClassifier.classify(429, "{}"))
        .isEqualTo(new Failed(Failed.Kind.SOFT, "rate_limited"));
  }

  @Test
  void configProblemsAreDefiniteConfigFailures() {
    assertThat(ResponseClassifier.classify(400, "{\"error\":{\"code\":\"unsupported_method\"}}"))
        .isEqualTo(new Failed(Failed.Kind.CONFIG, "unsupported_method"));
    assertThat(ResponseClassifier.classify(401, ""))
        .isEqualTo(new Failed(Failed.Kind.CONFIG, "bad_request"));
  }

  @ParameterizedTest
  @ValueSource(ints = {202, 204, 301, 404, 408, 409, 422, 500, 502, 503, 504, 599})
  void everythingElseIsUnknown_especially5xx(int status) {
    assertThat(ResponseClassifier.classify(status, "{\"status\":\"failed\"}"))
        .isEqualTo(new GatewayResult.Unknown("http_" + status));
  }
}
