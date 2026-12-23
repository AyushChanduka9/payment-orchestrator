package dev.payorch.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class BinomialBoundTest {
  /** With k = 0 the bound has a closed form: 1 - 0.05^(1/n), about 3/n (the "rule of three"). */
  @ParameterizedTest
  @CsvSource({"1", "20", "100", "598", "30000"})
  void noEventsAtAll_matchesTheClosedForm(long n) {
    assertThat(BinomialBound.upper(0, n, 0.95))
        .isCloseTo(1 - Math.pow(0.05, 1.0 / n), within(1e-9));
  }

  /** Upper ends of two-sided 90% Clopper-Pearson intervals: the same as one-sided 95%. */
  @ParameterizedTest
  @CsvSource({"1, 10, 0.3942", "5, 10, 0.7776", "9, 10, 0.9949", "2, 100, 0.0616"})
  void matchesPublishedValues(long k, long n, double expected) {
    assertThat(BinomialBound.upper(k, n, 0.95)).isCloseTo(expected, within(1e-4));
  }

  @Test
  void aboutSixHundredCleanRefusalsAreNeededForOneInTwoHundred() {
    assertThat(BinomialBound.upper(0, 597, 0.95)).isGreaterThan(0.005);
    assertThat(BinomialBound.upper(0, 598, 0.95)).isLessThan(0.005);
    assertThat(BinomialBound.upper(1, 946, 0.95)).isGreaterThan(0.005);
    assertThat(BinomialBound.upper(1, 947, 0.95)).isLessThan(0.005);
  }

  @Test
  void knowingNothingMeansAnythingIsPossible() {
    assertThat(BinomialBound.upper(0, 0, 0.95)).isEqualTo(1);
    assertThat(BinomialBound.upper(7, 7, 0.95)).isEqualTo(1);
    assertThatThrownBy(() -> BinomialBound.upper(3, 2, 0.95))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void largeCountsDoNotUnderflow() {
    assertThat(BinomialBound.upper(5_000, 100_000, 0.95)).isBetween(0.05, 0.052);
  }
}
