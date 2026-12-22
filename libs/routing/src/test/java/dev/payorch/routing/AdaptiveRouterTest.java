package dev.payorch.routing;

import static dev.payorch.core.PaymentMethod.CARD;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import dev.payorch.core.PaymentMethod;
import dev.payorch.routing.GatewayAvailability.Admission;
import dev.payorch.routing.RoutingDecision.Candidate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

class AdaptiveRouterTest {
  final List<GatewayOption> options =
      new ArrayList<>(
          List.of(
              new GatewayOption("alpha", 1, true, 200, 200),
              new GatewayOption("beta", 2, true, 50, 0),
              new GatewayOption("gamma", 3, true, 200, 200)));
  final InMemoryRoutingStats stats = new InMemoryRoutingStats(StatsWindow.defaults(), () -> 1_000L);
  final Map<String, Admission> admissions = new HashMap<>();

  final GatewayAvailability availability =
      new GatewayAvailability() {
        @Override
        public boolean allows(String g, PaymentMethod m) {
          return admissions.getOrDefault(g, Admission.NORMAL) != Admission.BLOCKED;
        }

        @Override
        public Map<String, Admission> admissions(List<String> gs, PaymentMethod m) {
          Map<String, Admission> out = new HashMap<>();
          for (String g : gs) out.put(g, admissions.getOrDefault(g, Admission.NORMAL));
          return out;
        }
      };

  Router router(RoutingStrategy s, double exploration) {
    return router(s, exploration, stats);
  }

  Router router(RoutingStrategy s, double exploration, RoutingStats st) {
    RoutingConfig d = RoutingConfig.defaults(s);
    RoutingConfig c =
        new RoutingConfig(
            s,
            d.tieMargin(),
            d.priorMean(),
            d.priorWeight(),
            d.minBankSamples(),
            exploration,
            d.failCostMinor());
    return new AdaptiveRouter(
        c, (m, cur) -> cur.equals("INR") ? options : List.of(), availability, st, new Random(1));
  }

  void results(String gateway, String bank, int ok, int bad) {
    for (int i = 0; i < ok; i++) stats.record(gateway, CARD, bank, true);
    for (int i = 0; i < bad; i++) stats.record(gateway, CARD, bank, false);
  }

  static RoutingRequest card(long amount, String... tried) {
    return new RoutingRequest(CARD, "INR", amount, "411111", Set.of(tried));
  }

  static Candidate candidate(RoutingDecision d, String g) {
    return d.candidates().stream().filter(c -> c.gateway().equals(g)).findFirst().orElseThrow();
  }

  @Test
  void staticUsesPriorityWhateverTheResults() {
    results("alpha", "nimbus", 0, 100);
    RoutingDecision d = router(RoutingStrategy.STATIC, 1).decide(card(10_000));
    assertThat(d.chosen()).isEqualTo("alpha");
    assertThat(d.exploration()).isFalse();
  }

  @Test
  void withNoResultsYetPriorityDecides() {
    assertThat(router(RoutingStrategy.SUCCESS_RATE, 0).choose(card(10_000))).contains("alpha");
  }

  @Test
  void successRateLeavesAFailingGateway() {
    results("alpha", "nimbus", 50, 50);
    results("beta", "nimbus", 95, 5);
    results("gamma", "nimbus", 80, 20);
    RoutingDecision d = router(RoutingStrategy.SUCCESS_RATE, 0).decide(card(10_000));
    assertThat(d.chosen()).isEqualTo("beta");
    assertThat(d.reason()).contains("best success rate");
    // (50 + 19.6) / (100 + 20): evidence plus the optimistic prior
    assertThat(candidate(d, "alpha").successRate()).isCloseTo(0.58, within(1e-9));
    assertThat(candidate(d, "alpha").level()).isEqualTo("bank");
  }

  @Test
  void aSmallGapIsATieAndPriorityDecides() {
    results("alpha", "nimbus", 97, 3);
    results("beta", "nimbus", 99, 1);
    RoutingDecision d = router(RoutingStrategy.SUCCESS_RATE, 0).decide(card(10_000));
    assertThat(d.chosen()).isEqualTo("alpha");
    assertThat(d.reason()).contains("tied");
  }

  @Test
  void aProblemAtOneBankOnlyMovesThatBank() {
    results("alpha", "nimbus", 20, 80);
    results("alpha", "vertex", 100, 0);
    Router r = router(RoutingStrategy.SUCCESS_RATE, 0);
    assertThat(r.choose(card(10_000))).contains("beta");
    assertThat(r.choose(new RoutingRequest(CARD, "INR", 10_000, "555555", Set.of())))
        .contains("alpha");
  }

  @Test
  void aThinBankBucketFallsBackToTheMethodLevel() {
    results("alpha", "nimbus", 5, 0); // looks fine, but it is five results
    results("alpha", "vertex", 20, 80);
    RoutingDecision d = router(RoutingStrategy.SUCCESS_RATE, 0).decide(card(10_000));
    assertThat(candidate(d, "alpha").level()).isEqualTo("method");
    assertThat(d.chosen()).isEqualTo("beta");
  }

  @Test
  void costAwareTakesTheCheapGatewayOnSmallPaymentsOnly() {
    results("alpha", "nimbus", 494, 6);
    results("beta", "nimbus", 485, 15);
    results("gamma", "nimbus", 494, 6);
    Router r = router(RoutingStrategy.COST_AWARE, 0);
    RoutingDecision small = r.decide(card(20_000));
    assertThat(small.chosen()).isEqualTo("beta");
    assertThat(r.choose(card(500_000))).contains("alpha");

    Candidate a = candidate(small, "alpha");
    assertThat(a.feeMinor()).isEqualTo(600);
    double p = a.successRate();
    assertThat(a.score()).isCloseTo(p * (20_000 - 600) - (1 - p) * 500, within(1e-6));
  }

  @Test
  void excludesDisabledTriedAndBlockedGateways_andSaysWhy() {
    options.set(0, new GatewayOption("alpha", 1, false, 200, 200));
    admissions.put("beta", Admission.BLOCKED);
    Router r = router(RoutingStrategy.SUCCESS_RATE, 0);
    RoutingDecision d = r.decide(card(10_000));
    assertThat(d.chosen()).isEqualTo("gamma");
    assertThat(candidate(d, "alpha").excluded()).isEqualTo("disabled");
    assertThat(candidate(d, "beta").excluded()).isEqualTo("breaker_open");

    RoutingDecision none = r.decide(card(10_000, "gamma"));
    assertThat(none.gateway()).isEmpty();
    assertThat(candidate(none, "gamma").excluded()).isEqualTo("already_tried");
    assertThat(r.choose(new RoutingRequest(CARD, "USD", 1, Set.of()))).isEmpty();
  }

  @Test
  void anAdmittedProbeGetsThePayment_evenWithTheWorstScore() {
    results("gamma", "nimbus", 0, 100);
    admissions.put("gamma", Admission.PROBE);
    RoutingDecision d = router(RoutingStrategy.SUCCESS_RATE, 0).decide(card(10_000));
    assertThat(d.chosen()).isEqualTo("gamma");
    assertThat(d.exploration()).isTrue();
    assertThat(d.reason()).contains("probe");
  }

  @Test
  void aFailoverNeverExploresOrProbes_unlessNothingElseIsLeft() {
    results("beta", "nimbus", 0, 100);
    admissions.put("beta", Admission.PROBE);
    Router r = router(RoutingStrategy.SUCCESS_RATE, 1);
    for (int i = 0; i < 50; i++) {
      RoutingDecision d = r.decide(card(10_000, "alpha"));
      assertThat(d.chosen()).isEqualTo("gamma");
      assertThat(d.exploration()).isFalse();
    }
    assertThat(r.choose(card(10_000, "alpha", "gamma"))).contains("beta");
  }

  @Test
  void explorationHappensButStaysUnderItsCap() {
    results("alpha", "nimbus", 10, 10); // little evidence: samples often disagree with the average
    results("beta", "nimbus", 14, 6);
    results("gamma", "nimbus", 13, 7);
    Router r = router(RoutingStrategy.SUCCESS_RATE, 0.05);
    int explored = 0;
    for (int i = 0; i < 10_000; i++) {
      RoutingDecision d = r.decide(card(10_000));
      if (d.exploration()) {
        explored++;
        assertThat(d.reason()).contains("exploration");
      }
    }
    assertThat(explored).isBetween(300, 500);
  }

  @Test
  void whenStatsAreDownItFallsBackToStaticPriority() {
    RoutingStats down =
        new RoutingStats() {
          @Override
          public void record(String g, PaymentMethod m, String b, boolean s) {}

          @Override
          public Map<String, GatewayCounts> read(List<String> g, PaymentMethod m, String b) {
            throw new Unavailable("down", null);
          }
        };
    RoutingDecision d = router(RoutingStrategy.SUCCESS_RATE, 1, down).decide(card(10_000));
    assertThat(d.chosen()).isEqualTo("alpha");
    assertThat(d.statsAvailable()).isFalse();
    assertThat(d.exploration()).isFalse();
    assertThat(d.reason()).contains("stats unavailable");
  }

  @Test
  void feesRoundHalfUp() {
    assertThat(new GatewayOption("x", 1, true, 50, 0).feeMinor(100)).isEqualTo(1); // 0.5 -> 1
    assertThat(new GatewayOption("x", 1, true, 200, 200).feeMinor(10_000)).isEqualTo(400);
  }

  @Test
  void breakerAndStatsAreReadAtTheSameTime() {
    // Each read waits for the other to have started: done one after the other, this would time out.
    var bothStarted = new java.util.concurrent.CyclicBarrier(2);
    RoutingStats meeting =
        new RoutingStats() {
          @Override
          public void record(String g, PaymentMethod m, String b, boolean s) {}

          @Override
          public Map<String, GatewayCounts> read(List<String> g, PaymentMethod m, String b) {
            meet(bothStarted);
            return Map.of();
          }
        };
    GatewayAvailability slow =
        (g, m) -> {
          if (g.equals("alpha")) meet(bothStarted);
          return true;
        };
    Router r =
        new AdaptiveRouter(
            RoutingConfig.defaults(RoutingStrategy.SUCCESS_RATE),
            (m, c) -> options,
            slow,
            meeting,
            new Random(1),
            Thread::startVirtualThread);
    assertThat(r.choose(card(10_000))).isPresent();
  }

  private static void meet(java.util.concurrent.CyclicBarrier b) {
    try {
      b.await(5, java.util.concurrent.TimeUnit.SECONDS);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }
}
