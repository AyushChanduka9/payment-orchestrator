package dev.payorch.core;

import static org.assertj.core.api.Assertions.assertThat;

import dev.payorch.core.FinalityPolicy.Evidence;
import dev.payorch.core.FinalityPolicy.Reason;
import dev.payorch.core.FinalityPolicy.Wait;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;
import net.jqwik.api.constraints.Size;
import org.junit.jupiter.api.Test;

class FinalityPolicyTest {
  static final double LIMIT = 0.005;

  static Evidence evidence(long clean, Map<Integer, Long> chargedAfter) {
    return new Evidence(clean, new TreeMap<>(chargedAfter));
  }

  @Test
  void aGatewayThatNeverTookBackARefusalIsBelievedAtOnce() {
    Wait w = FinalityPolicy.choose(evidence(1_000, Map.of()), LIMIT);
    assertThat(w.seconds()).isZero();
    assertThat(w.reason()).isEqualTo(Reason.PROVEN);
  }

  @Test
  void waitsJustLongEnoughToSeeTheLateCharges() {
    // Seen at the 2 s and the 5 s question, never later: 5 s is enough.
    Wait w = FinalityPolicy.choose(evidence(1_000, Map.of(2, 40L, 5, 20L)), LIMIT);
    assertThat(w.seconds()).isEqualTo(5);
    assertThat(w.missed()).isZero();
  }

  @Test
  void aNewGatewayGetsTheLongestWait() {
    Wait w = FinalityPolicy.choose(Evidence.NONE, LIMIT);
    assertThat(w.seconds()).isEqualTo(30);
    assertThat(w.reason()).isEqualTo(Reason.TOO_LITTLE_EVIDENCE);
    assertThat(w.bound()).isEqualTo(1);
    assertThat(FinalityPolicy.choose(evidence(20, Map.of()), LIMIT).reason())
        .isEqualTo(Reason.TOO_LITTLE_EVIDENCE);
  }

  @Test
  void saysSoWhenNoWaitIsLongEnough() {
    Wait w = FinalityPolicy.choose(evidence(1_000, Map.of(60, 30L)), LIMIT);
    assertThat(w.seconds()).isEqualTo(30);
    assertThat(w.reason()).isEqualTo(Reason.TOO_RISKY);
  }

  @Property
  void moreLateChargesNeverShortenTheWait_moreCleanRefusalsNeverLengthenIt(
      @ForAll @IntRange(max = 5_000) int clean,
      @ForAll @Size(9) List<@IntRange(max = 30) Integer> counts,
      @ForAll @IntRange(max = 8) int where) {
    List<Integer> steps = List.of(0, 2, 5, 10, 20, 30, 60, 180, 600);
    TreeMap<Integer, Long> charged = new TreeMap<>();
    for (int i = 1; i < steps.size(); i++) charged.put(steps.get(i), (long) counts.get(i));
    int now = FinalityPolicy.choose(new Evidence(clean, charged), LIMIT).seconds();
    assertThat(FinalityPolicy.choose(new Evidence(clean + 100, charged), LIMIT).seconds())
        .isLessThanOrEqualTo(now);
    TreeMap<Integer, Long> more = new TreeMap<>(charged);
    more.merge(steps.get(where), 1L, Long::sum);
    assertThat(FinalityPolicy.choose(new Evidence(clean, more), LIMIT).seconds())
        .isGreaterThanOrEqualTo(now);
  }

  /**
   * Is the promise kept? 10,000 gateways take back a random share of their refusals, after random
   * times. For each one we know the true risk that is left after the chosen wait. "Proven" waits
   * whose true risk is above the limit must stay within the 5% that 95% confidence allows.
   */
  @Test
  void aProvenWaitBreaksTheLimitInAtMostFivePercentOfGateways() {
    Random random = new Random(42);
    int proven = 0;
    int broken = 0;
    for (int g = 0; g < 10_000; g++) {
      // Near the limit is where mistakes are possible, so most gateways are put there.
      double share = 0.02 * random.nextDouble();
      double typical = 2 + 20 * random.nextDouble();
      Evidence e = observe(random, 200 + random.nextInt(3_000), share, typical);
      Wait w = FinalityPolicy.choose(e, LIMIT);
      if (w.reason() != Reason.PROVEN) continue;
      proven++;
      if (share * Math.exp(-w.seconds() / typical) > LIMIT) broken++;
    }
    assertThat(proven).isGreaterThan(3_000);
    assertThat((double) broken / proven).isLessThan(0.05);
  }

  /** The hardest case for the bound: a true risk only just above the limit. */
  @Test
  void aRiskJustAboveTheLimitIsMistakenForSafeInAtMostFivePercent() {
    Random random = new Random(7);
    int wrong = 0;
    for (int i = 0; i < 20_000; i++) {
      long k = 0;
      for (int j = 0; j < 1_500; j++) if (random.nextDouble() < LIMIT * 1.0001) k++;
      Wait w = FinalityPolicy.choose(evidence(1_500 - k, k == 0 ? Map.of() : Map.of(60, k)), LIMIT);
      if (w.reason() == Reason.PROVEN) wrong++;
    }
    assertThat(wrong / 20_000.0).isLessThan(0.055); // 5% plus three standard errors
  }

  /**
   * 95% holds for ONE look. The engine looks again and again as evidence grows, and only has to be
   * wrong once. This measures how much that weakens the promise; the number is in RESULTS.md.
   */
  @Test
  void lookingAgainAndAgainWeakensThePromise() {
    Random random = new Random(11);
    int everWrong = 0;
    int runs = 4_000;
    for (int i = 0; i < runs; i++) {
      long k = 0;
      for (int n = 1; n <= 5_000; n++) {
        if (random.nextDouble() < LIMIT * 1.0001) k++;
        if (n % 50 == 0 && BinomialBound.upper(k, n, 0.95) <= LIMIT) {
          everWrong++;
          break;
        }
      }
    }
    System.out.printf("ever wrong in 100 looks: %.1f%%%n", 100.0 * everWrong / runs);
    assertThat((double) everWrong / runs).isBetween(0.05, 0.35);
  }

  static Evidence observe(Random random, int n, double share, double typicalSeconds) {
    TreeMap<Integer, Long> charged = new TreeMap<>();
    long clean = 0;
    for (int i = 0; i < n; i++) {
      double at = -typicalSeconds * Math.log(1 - random.nextDouble());
      if (random.nextDouble() >= share || at > 600) clean++;
      else {
        int seen =
            List.of(2, 5, 10, 20, 30, 60, 180, 600).stream()
                .filter(s -> s >= at)
                .findFirst()
                .orElseThrow();
        charged.merge(seen, 1L, Long::sum);
      }
    }
    return new Evidence(clean, charged);
  }

  @Test
  void aGatewayThatSuddenlyTakesBackManyRefusalsHasChanged() {
    Evidence honest = evidence(3_000, Map.of());
    assertThat(FinalityPolicy.changed(2, 200, honest)).isFalse(); // two could be chance
    assertThat(FinalityPolicy.changed(5, 200, honest)).isTrue();
    // The same five are nothing new at a gateway that always was like this.
    assertThat(FinalityPolicy.changed(5, 200, evidence(2_900, Map.of(5, 100L)))).isFalse();
    assertThat(FinalityPolicy.changed(5, 5, Evidence.NONE)).isFalse(); // no history to contradict
  }
}
