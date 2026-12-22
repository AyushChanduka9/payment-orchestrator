package dev.payorch.worker;

import static org.assertj.core.api.Assertions.assertThat;

import dev.payorch.worker.resolver.ResolverConfig;
import dev.payorch.worker.reversal.ReversalConfig;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/** Invariants between settings that, if broken, cause double work or hammering a gateway. */
class JobConfigTest {
  // connect 1s + read 3s: the longest one gateway call can take (see WorkerConfig)
  static final Duration WORST_CALL = Duration.ofSeconds(4);

  @Test
  void aClaimLeaseOutlastsTheSlowestGatewayCall_soTwoWorkersNeverCheckTheSameAttempt() {
    assertThat(ResolverConfig.defaults().claimLease()).isGreaterThan(WORST_CALL.multipliedBy(3));
    assertThat(ReversalConfig.defaults().claimLease()).isGreaterThan(WORST_CALL.multipliedBy(3));
  }

  @Test
  void backoffGrowsFromABasePositiveDelayToACap() {
    ResolverConfig r = ResolverConfig.defaults();
    assertThat(r.backoffBase()).isPositive().isLessThanOrEqualTo(r.backoffCap());
    ReversalConfig v = ReversalConfig.defaults();
    assertThat(v.retryBase()).isPositive().isLessThanOrEqualTo(v.retryCap());
  }

  @Test
  void aNotFoundIsNotBelievedImmediately() {
    assertThat(ResolverConfig.defaults().minNotFoundAge())
        .isGreaterThanOrEqualTo(Duration.ofSeconds(1));
  }

  @Test
  void aParkedPaymentIsRecheckedLessOftenThanALivePendingOne() {
    ResolverConfig r = ResolverConfig.defaults();
    assertThat(r.needsReviewRecheck()).isGreaterThan(r.backoffCap());
  }

  @Test
  void aReversalGivesUpOnlyAfterSeveralTries() {
    assertThat(ReversalConfig.defaults().maxTries()).isBetween(3, 20);
  }
}
