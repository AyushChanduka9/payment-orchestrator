package dev.payorch.core;

import static org.assertj.core.api.Assertions.assertThat;

import dev.payorch.core.GatewayResult.Failed;
import org.junit.jupiter.api.Test;

/** The spec's retry and failover policy table, row by row. */
class FailureClassifierTest {
  @Test
  void successIsDone() {
    assertThat(FailureClassifier.classify(new GatewayResult.Success("g", 1)))
        .isEqualTo(FailureAction.DONE);
  }

  @Test
  void hardDeclineStopsAndNeverFailsOver() {
    assertThat(FailureClassifier.classify(new GatewayResult.Declined("insufficient_funds")))
        .isEqualTo(FailureAction.STOP);
  }

  @Test
  void softDefiniteFailsOverImmediately() {
    assertThat(FailureClassifier.classify(new Failed(Failed.Kind.SOFT, "rate_limited")))
        .isEqualTo(FailureAction.FAILOVER);
  }

  @Test
  void unknownMustBeResolvedFirst() {
    assertThat(FailureClassifier.classify(new GatewayResult.Unknown("timeout")))
        .isEqualTo(FailureAction.RESOLVE);
  }

  @Test
  void configErrorDisablesTheGatewayThenFailsOver() {
    assertThat(FailureClassifier.classify(new Failed(Failed.Kind.CONFIG, "unsupported_method")))
        .isEqualTo(FailureAction.FAILOVER_AND_DISABLE);
  }
}
