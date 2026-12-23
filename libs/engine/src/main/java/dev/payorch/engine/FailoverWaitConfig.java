package dev.payorch.engine;

import dev.payorch.core.FinalityPolicy;
import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;

/**
 * @param fixedWait seconds, for {@code FIXED}; one of the policy's waits
 * @param followUp when the gateway is asked again after the failover, seconds after its "no". A
 *     refusal counts as kept only after the last of them
 * @param riskLimit for merchants without their own: at most this share of failovers may turn into a
 *     double charge
 */
public record FailoverWaitConfig(
    Mode mode, int fixedWait, List<Integer> followUp, double riskLimit, Duration evidenceMaxAge) {

  public enum Mode {
    /** Believe every "no" at once and never ask again. */
    OFF,
    /** The same wait for every gateway. */
    FIXED,
    /** As long as the gateway's own record requires. */
    LEARNED
  }

  public FailoverWaitConfig {
    followUp = List.copyOf(followUp);
    int longest = FinalityPolicy.WAITS.get(FinalityPolicy.WAITS.size() - 1);
    if (!FinalityPolicy.WAITS.contains(fixedWait)) {
      throw new IllegalArgumentException("fixed wait must be one of " + FinalityPolicy.WAITS);
    }
    if (followUp.isEmpty()
        || followUp.get(0) <= longest
        || !followUp.stream().sorted().distinct().toList().equals(followUp)) {
      throw new IllegalArgumentException(
          "follow-up times must rise and start after " + longest + " s");
    }
    if (!(riskLimit > 0 && riskLimit < 1)) {
      throw new IllegalArgumentException("risk limit must be between 0 and 1");
    }
  }

  public static FailoverWaitConfig of(Mode mode, int fixedWait) {
    return new FailoverWaitConfig(
        mode, fixedWait, List.of(60, 180, 600), 0.005, Duration.ofSeconds(5));
  }

  /** The first question after {@code seconds}; null when there is none left. */
  Integer questionAfter(double seconds) {
    return questions().filter(q -> q > seconds).findFirst().orElse(null);
  }

  /** The first question at which a charge that is visible after {@code seconds} would be seen. */
  int questionThatSees(double seconds) {
    return questions()
        .filter(q -> q > 0 && q >= seconds)
        .findFirst()
        .orElse((int) Math.ceil(seconds));
  }

  /** All moments at which the gateway is asked, in order. */
  Stream<Integer> questions() {
    return Stream.concat(FinalityPolicy.WAITS.stream(), followUp.stream());
  }
}
