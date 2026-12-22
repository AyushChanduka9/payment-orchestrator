package dev.payorch.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.util.Random;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class BetaSamplerTest {
  /** Mean a/(a+b) and variance ab/((a+b)^2(a+b+1)) are the textbook values. */
  @ParameterizedTest
  @CsvSource({"19.6,0.4", "1,1", "0.5,0.5", "300,10", "5,40"})
  void matchesTheMeanAndVarianceOfABetaDistribution(double a, double b) {
    Random r = new Random(42);
    int n = 100_000;
    double sum = 0, sq = 0;
    for (int i = 0; i < n; i++) {
      double x = BetaSampler.sample(a, b, r);
      assertThat(x).isBetween(0.0, 1.0);
      sum += x;
      sq += x * x;
    }
    double mean = sum / n, var = sq / n - mean * mean;
    double wantVar = a * b / ((a + b) * (a + b) * (a + b + 1));
    assertThat(mean).isCloseTo(a / (a + b), within(0.005));
    assertThat(var).isCloseTo(wantVar, within(0.05 * wantVar + 1e-6));
  }
}
