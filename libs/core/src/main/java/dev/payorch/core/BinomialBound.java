package dev.payorch.core;

/** What a few counted events allow us to say about how often something really happens. */
public final class BinomialBound {
  private BinomialBound() {}

  /**
   * One-sided upper bound (Clopper-Pearson, exact): if the true share were higher than this, seeing
   * {@code k} or fewer events in {@code n} would have had a chance below {@code 1 - confidence}.
   *
   * <p>Why not {@code k / n}: after 0 events in 20 that says "never". This says "below 14%".
   */
  public static double upper(long k, long n, double confidence) {
    if (k < 0 || n < 0 || k > n) throw new IllegalArgumentException(k + " of " + n);
    if (k == n) return 1; // also n == 0: we know nothing
    double lo = (double) k / n;
    double hi = 1;
    for (int i = 0; i < 60; i++) {
      double mid = (lo + hi) / 2;
      if (atMost(k, n, mid) > 1 - confidence) lo = mid;
      else hi = mid;
    }
    return hi; // the cautious end of the last interval
  }

  /** P(X &lt;= k) for X ~ Binomial(n, p). Terms are built from logarithms: (1-p)^n underflows. */
  public static double atMost(long k, long n, double p) {
    if (k >= n || p <= 0) return 1;
    if (k < 0 || p >= 1) return 0;
    double logOdds = Math.log(p) - Math.log1p(-p);
    double logTerm = n * Math.log1p(-p);
    double sum = Math.exp(logTerm);
    for (long i = 1; i <= k; i++) {
      logTerm += Math.log((double) (n - i + 1) / i) + logOdds;
      sum += Math.exp(logTerm);
    }
    return Math.min(1, sum);
  }
}
