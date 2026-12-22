package dev.payorch.routing;

import java.util.random.RandomGenerator;

/**
 * Draws from a Beta(alpha, beta) distribution: "a plausible success rate, given this many successes
 * and faults". Beta is built from two Gamma draws, X / (X + Y); Gamma uses Marsaglia and Tsang's
 * method (2000).
 */
final class BetaSampler {
  private BetaSampler() {}

  static double sample(double alpha, double beta, RandomGenerator random) {
    double x = gamma(alpha, random);
    double y = gamma(beta, random);
    // Tiny shapes can underflow both draws to zero; the mean is then the least surprising answer.
    return x + y == 0 ? alpha / (alpha + beta) : x / (x + y);
  }

  private static double gamma(double shape, RandomGenerator random) {
    if (shape < 1) {
      // The method needs shape >= 1; this identity lifts smaller shapes.
      return gamma(shape + 1, random) * Math.pow(1 - random.nextDouble(), 1 / shape);
    }
    double d = shape - 1.0 / 3;
    double c = 1 / Math.sqrt(9 * d);
    while (true) {
      double z = random.nextGaussian();
      double v = Math.pow(1 + c * z, 3);
      if (v <= 0) continue;
      double u = 1 - random.nextDouble(); // (0, 1], so log(u) is finite
      if (Math.log(u) < 0.5 * z * z + d - d * v + d * Math.log(v)) return d * v;
    }
  }
}
