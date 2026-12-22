package dev.payorch.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import dev.payorch.core.GatewayResult;
import dev.payorch.core.GatewayResult.Failed;
import dev.payorch.core.StatusAnswer;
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

  // ---- status API ----------------------------------------------------------------------------

  @Test
  void statusBodiesMapToAnswers() {
    assertThat(ResponseClassifier.classifyStatus(200, "{\"status\":\"succeeded\"}"))
        .isEqualTo(StatusAnswer.SUCCEEDED);
    assertThat(ResponseClassifier.classifyStatus(200, "{\"status\":\"declined\"}"))
        .isEqualTo(StatusAnswer.DECLINED);
    assertThat(ResponseClassifier.classifyStatus(200, "{\"status\":\"failed\"}"))
        .isEqualTo(StatusAnswer.FAILED);
    assertThat(ResponseClassifier.classifyStatus(200, "{\"status\":\"pending\"}"))
        .isEqualTo(StatusAnswer.PENDING);
  }

  @Test
  void onlyAnExplicitNotFoundBodyCountsAsNotFound() {
    assertThat(ResponseClassifier.classifyStatus(404, "{\"id\":\"x\",\"status\":\"not_found\"}"))
        .isEqualTo(StatusAnswer.NOT_FOUND);
    assertThat(ResponseClassifier.classifyStatus(404, "<html>Not Found</html>"))
        .isEqualTo(StatusAnswer.UNAVAILABLE);
    assertThat(ResponseClassifier.classifyStatus(404, "")).isEqualTo(StatusAnswer.UNAVAILABLE);
    assertThat(ResponseClassifier.classifyStatus(404, "{\"error\":{\"code\":\"unknown_gateway\"}}"))
        .isEqualTo(StatusAnswer.UNAVAILABLE);
  }

  @ParameterizedTest
  @ValueSource(ints = {500, 502, 503, 504, 429, 401, 400, 301})
  void everythingElseTellsUsNothing(int status) {
    assertThat(ResponseClassifier.classifyStatus(status, "{\"status\":\"succeeded\"}"))
        .isEqualTo(StatusAnswer.UNAVAILABLE);
  }

  @Test
  void anUnrecognisedOrMissingStatusIsUnavailable() {
    assertThat(ResponseClassifier.classifyStatus(200, "{\"status\":\"weird\"}"))
        .isEqualTo(StatusAnswer.UNAVAILABLE);
    assertThat(ResponseClassifier.classifyStatus(200, "garbage"))
        .isEqualTo(StatusAnswer.UNAVAILABLE);
    assertThat(ResponseClassifier.classifyStatus(200, "{}")).isEqualTo(StatusAnswer.UNAVAILABLE);
  }

  // ---- reversals -----------------------------------------------------------------------------

  @Test
  void aCreatedReversalIsDone() {
    assertThat(ResponseClassifier.classifyReversal(201, "{\"status\":\"succeeded\"}"))
        .isEqualTo(new ReversalResult.Done());
    assertThat(ResponseClassifier.classifyReversal(201, "{\"status\":\"voided\"}"))
        .isEqualTo(new ReversalResult.Done());
  }

  @Test
  void aClosedVoidWindowIsReportedSoWeCanRefundInstead() {
    assertThat(
            ResponseClassifier.classifyReversal(
                409, "{\"error\":{\"code\":\"void_window_closed\"}}"))
        .isEqualTo(new ReversalResult.WindowClosed());
  }

  @Test
  void definiteRefusalsAreRejected() {
    assertThat(
            ResponseClassifier.classifyReversal(
                409, "{\"error\":{\"code\":\"charge_not_refundable\"}}"))
        .isEqualTo(new ReversalResult.Rejected("charge_not_refundable"));
    assertThat(
            ResponseClassifier.classifyReversal(
                422, "{\"error\":{\"code\":\"refund_exceeds_captured\"}}"))
        .isEqualTo(new ReversalResult.Rejected("refund_exceeds_captured"));
    assertThat(ResponseClassifier.classifyReversal(400, "{}"))
        .isEqualTo(new ReversalResult.Rejected("bad_request"));
  }

  @ParameterizedTest
  @ValueSource(ints = {202, 429, 500, 502, 503, 504, 0})
  void anythingElseMustBeRetriedWithTheSameId(int status) {
    assertThat(ResponseClassifier.classifyReversal(status, ""))
        .isInstanceOf(ReversalResult.Unknown.class);
  }

  @Test
  void a201WeCannotReadIsStillUnknown() {
    assertThat(ResponseClassifier.classifyReversal(201, "garbage"))
        .isInstanceOf(ReversalResult.Unknown.class);
  }

  @Test
  void aConfirmedChargeKeepsItsReferenceAndFee_forTheLedger() {
    var r =
        ResponseClassifier.statusReport(
            200, "{\"status\":\"succeeded\",\"gateway_ref\":\"gw_9\",\"fee_minor\":210}");
    assertThat(r)
        .isEqualTo(new dev.payorch.core.StatusReport(StatusAnswer.SUCCEEDED, "gw_9", 210L));
    assertThat(ResponseClassifier.statusReport(200, "{\"status\":\"succeeded\"}").feeMinor())
        .isNull();
  }
}
