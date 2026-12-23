package dev.payorch.core;

import java.util.List;
import java.util.NavigableMap;
import java.util.TreeMap;

/**
 * How long a gateway's "not charged" must stand before we believe it and try another gateway.
 *
 * <p>Pure: counts in, wait out. A gateway that has taken back many of its refusals gets a longer
 * wait, one that never did gets none, and one we know too little about gets the longest.
 */
public final class FinalityPolicy {
  /** The possible waits, in seconds. The gateway is asked again at each of these moments. */
  public static final List<Integer> WAITS = List.of(0, 2, 5, 10, 20, 30);

  static final double CONFIDENCE = 0.95;

  /** A change is only believed if chance alone would show it less than once in 1,000 looks. */
  static final double CHANGE_CHANCE = 0.001;

  static final int CHANGE_MIN_CHARGES = 3;

  private FinalityPolicy() {}

  public enum Reason {
    /** The bound is within the limit. */
    PROVEN,
    /** Nothing contradicts the limit, but there are too few refusals to promise it. */
    TOO_LITTLE_EVIDENCE,
    /** Even after the longest wait this gateway charges more often than the limit allows. */
    TOO_RISKY
  }

  /**
   * @param clean refusals that were followed to the end and stayed refusals
   * @param chargedAfter refusals that became charges: seconds until we could see it, and how many
   */
  public record Evidence(long clean, NavigableMap<Integer, Long> chargedAfter) {
    public static final Evidence NONE = new Evidence(0, new TreeMap<>());

    public long refusals() {
      return clean + charged();
    }

    public long charged() {
      return chargedAfter.values().stream().mapToLong(Long::longValue).sum();
    }

    /** Charges that a wait of {@code seconds} would have missed. */
    public long missedBy(int seconds) {
      return chargedAfter.tailMap(seconds, false).values().stream()
          .mapToLong(Long::longValue)
          .sum();
    }
  }

  /**
   * @param missed how many known charges came later than this wait
   * @param bound at most this share of refusals becomes a charge after the wait (95% confidence)
   */
  public record Wait(
      int seconds, Reason reason, long refusals, long missed, double bound, double limit) {}

  /** The shortest wait whose bound is within the limit, otherwise the longest one. */
  public static Wait choose(Evidence e, double limit) {
    long n = e.refusals();
    int longest = WAITS.get(WAITS.size() - 1);
    for (int w : WAITS) {
      long missed = e.missedBy(w);
      double bound = BinomialBound.upper(missed, n, CONFIDENCE);
      if (bound <= limit) return new Wait(w, Reason.PROVEN, n, missed, bound, limit);
      if (w == longest) {
        Reason why = missed > limit * n ? Reason.TOO_RISKY : Reason.TOO_LITTLE_EVIDENCE;
        return new Wait(w, why, n, missed, bound, limit);
      }
    }
    throw new IllegalStateException("no waits configured");
  }

  /**
   * Has this gateway started to take back far more refusals than it used to? Then its history says
   * nothing about today, and the caller drops it.
   *
   * @param recent how many refusals the recent window holds, finished or not: counting the
   *     unfinished ones as clean can only make us slower to call it a change
   */
  public static boolean changed(long recentCharged, long recent, Evidence before) {
    if (recentCharged < CHANGE_MIN_CHARGES) return false;
    // One imagined charge more than was seen, so that a short clean history does not mean "never".
    double usual = (before.charged() + 1.0) / (before.refusals() + 2.0);
    return 1 - BinomialBound.atMost(recentCharged - 1, recent, usual) < CHANGE_CHANCE;
  }
}
