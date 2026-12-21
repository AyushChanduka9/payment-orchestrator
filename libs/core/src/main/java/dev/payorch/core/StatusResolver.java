package dev.payorch.core;

/**
 * Decides what a status-API answer means for an attempt whose outcome we do not know.
 *
 * <p>The safety rule: only {@code FAILED} and a (sufficiently old) {@code NOT_FOUND} allow
 * failover. Pending, an erroring status API, or running out of time never do; running out of time
 * parks the payment for a human ({@code needs_review}) instead.
 */
public final class StatusResolver {
  private StatusResolver() {}

  /**
   * @param attemptAgeMs how long ago the attempt started
   * @param minNotFoundAgeMs a 404 is only believed once the attempt is at least this old: a gateway
   *     may not know about a charge it is still receiving. This assumes read-after-write
   *     consistency after that delay (recorded in DECISIONS).
   * @param pastDeadline whether the payment's resolution deadline has passed
   */
  public static ResolverDecision decide(
      StatusAnswer answer, long attemptAgeMs, long minNotFoundAgeMs, boolean pastDeadline) {
    switch (answer) {
      case SUCCEEDED -> {
        return new ResolverDecision.Resolved(AttemptOutcome.SUCCEEDED);
      }
      case DECLINED -> {
        return new ResolverDecision.Resolved(AttemptOutcome.DECLINED);
      }
      case FAILED -> {
        return new ResolverDecision.Resolved(AttemptOutcome.FAILED);
      }
      case NOT_FOUND -> {
        if (attemptAgeMs >= minNotFoundAgeMs) {
          return new ResolverDecision.Resolved(AttemptOutcome.FAILED);
        }
      }
      case PENDING, UNAVAILABLE -> {}
    }
    return pastDeadline
        ? new ResolverDecision.DeadlineExceeded()
        : new ResolverDecision.StillUnknown();
  }
}
