package dev.payorch.routing;

import dev.payorch.routing.GatewayAvailability.Admission;
import dev.payorch.routing.RoutingDecision.Candidate;
import dev.payorch.routing.RoutingStats.Counts;
import dev.payorch.routing.RoutingStats.GatewayCounts;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.function.ToDoubleFunction;
import java.util.random.RandomGenerator;

/**
 * Filters gateways to the eligible ones, then scores them with the configured strategy.
 *
 * <p>Order of precedence for a payment's first attempt:
 *
 * <ol>
 *   <li>an admitted half-open probe, whatever its score: otherwise a recovering gateway with a bad
 *       record would never be tested and its breaker would never close;
 *   <li>a Thompson-sampling exploration pick, within the exploration budget;
 *   <li>the best score, with near-ties going to static priority.
 * </ol>
 *
 * <p>A failover attempt uses only the last rule: a customer who already hit one failure is not a
 * test subject.
 */
public final class AdaptiveRouter implements Router {
  private final RoutingConfig config;
  private final GatewayCatalog catalog;
  private final GatewayAvailability availability;
  private final RoutingStats stats;
  private final RandomGenerator random;
  private final ExplorationBudget budget;
  private final Executor reads;

  public AdaptiveRouter(
      RoutingConfig config,
      GatewayCatalog catalog,
      GatewayAvailability availability,
      RoutingStats stats,
      RandomGenerator random) {
    this(config, catalog, availability, stats, random, Runnable::run);
  }

  /**
   * @param reads runs the stats read while the caller reads breaker states
   */
  public AdaptiveRouter(
      RoutingConfig config,
      GatewayCatalog catalog,
      GatewayAvailability availability,
      RoutingStats stats,
      RandomGenerator random,
      Executor reads) {
    this.reads = reads;
    this.config = config;
    this.catalog = catalog;
    this.availability = availability;
    this.stats = stats;
    this.random = random;
    this.budget = new ExplorationBudget(config.explorationShare());
  }

  private static final Comparator<Candidate> BY_PRIORITY =
      Comparator.comparingInt(Candidate::priority);

  @Override
  public RoutingDecision decide(RoutingRequest r) {
    List<GatewayOption> options = catalog.options(r.method(), r.currency());
    // Read once: a switch in the middle of a decision must not mix two strategies.
    RoutingStrategy strategy = catalog.strategy().orElse(config.strategy());
    List<String> open =
        options.stream()
            .filter(o -> o.enabled() && !r.triedGateways().contains(o.gateway()))
            .map(GatewayOption::gateway)
            .toList();
    // Two independent reads of a shared store: waiting for both at once halves the time.
    CompletableFuture<Map<String, GatewayCounts>> pendingCounts =
        open.isEmpty()
            ? CompletableFuture.completedFuture(Map.of())
            : CompletableFuture.supplyAsync(
                () -> stats.read(open, r.method(), BankBuckets.of(r.method(), r.instrument())),
                reads);
    Map<String, Admission> admissions =
        open.isEmpty() ? Map.of() : availability.admissions(open, r.method());
    boolean failover = !r.triedGateways().isEmpty();
    boolean normalLeft = admissions.containsValue(Admission.NORMAL);

    boolean statsAvailable = true;
    Map<String, GatewayCounts> counts = Map.of();
    try {
      counts = pendingCounts.join();
    } catch (CompletionException e) {
      if (!(e.getCause() instanceof RoutingStats.Unavailable)) throw e;
      statsAvailable = false;
    }

    List<Candidate> all = new ArrayList<>();
    for (GatewayOption o : options) {
      String excluded = null;
      if (!o.enabled()) {
        excluded = "disabled";
      } else if (r.triedGateways().contains(o.gateway())) {
        excluded = "already_tried";
      } else if (admissions.get(o.gateway()) == Admission.BLOCKED) {
        excluded = "breaker_open";
      } else if (failover && normalLeft && admissions.get(o.gateway()) == Admission.PROBE) {
        excluded = "probe_not_used_on_failover";
      }
      all.add(
          score(strategy, o, r.amountMinor(), excluded, statsAvailable, counts.get(o.gateway())));
    }
    List<Candidate> eligible =
        all.stream().filter(c -> c.excluded() == null).sorted(BY_PRIORITY).toList();
    if (eligible.isEmpty()) {
      return decision(strategy, null, "no eligible gateway", false, statsAvailable, all);
    }

    if (!failover) {
      for (Candidate c : eligible) {
        if (admissions.get(c.gateway()) == Admission.PROBE) {
          return decision(
              strategy,
              c,
              "probe: circuit breaker is half-open, testing recovery",
              true,
              statsAvailable,
              all);
        }
      }
    }
    if (strategy == RoutingStrategy.STATIC) {
      return decision(strategy, eligible.get(0), "static priority", false, statsAvailable, all);
    }
    if (!statsAvailable) {
      return decision(
          strategy, eligible.get(0), "stats unavailable: static priority", false, false, all);
    }

    Candidate best = best(strategy, eligible);
    if (!failover && eligible.size() > 1) {
      budget.earn();
      Candidate sampled = max(eligible, c -> sampledScore(strategy, c, r.amountMinor()));
      if (!sampled.gateway().equals(best.gateway()) && budget.trySpend()) {
        return decision(
            strategy,
            sampled,
            String.format(
                Locale.ROOT,
                "exploration: sampled %s, usual pick is %s",
                percent(sampled.sampledRate()),
                best.gateway()),
            true,
            true,
            all);
      }
    }
    return decision(strategy, best, reason(strategy, best, eligible), false, true, all);
  }

  private Candidate score(
      RoutingStrategy strategy,
      GatewayOption o,
      long amount,
      String excluded,
      boolean statsAvailable,
      GatewayCounts gc) {
    long fee = o.feeMinor(amount);
    if (!statsAvailable) {
      return new Candidate(o.gateway(), o.priority(), excluded, null, 0, 0, null, null, fee, null);
    }
    GatewayCounts known = gc == null ? GatewayCounts.NONE : gc;
    boolean bankLevel = known.bank().total() >= config.minBankSamples();
    Counts c = bankLevel ? known.bank() : known.method();
    double a = c.successes() + config.priorMean() * config.priorWeight();
    double b = c.faults() + (1 - config.priorMean()) * config.priorWeight();
    double mean = a / (a + b);
    Double sample =
        excluded == null && strategy != RoutingStrategy.STATIC
            ? BetaSampler.sample(a, b, random)
            : null;
    return new Candidate(
        o.gateway(),
        o.priority(),
        excluded,
        bankLevel ? "bank" : "method",
        c.successes(),
        c.faults(),
        mean,
        sample,
        fee,
        value(strategy, mean, amount, fee));
  }

  /** What a gateway with success rate {@code p} is worth for this payment under the strategy. */
  private Double value(RoutingStrategy strategy, double p, long amount, long fee) {
    return switch (strategy) {
      case STATIC -> null;
      case SUCCESS_RATE -> p;
      case COST_AWARE -> p * (amount - fee) - (1 - p) * config.failCostMinor();
    };
  }

  private double sampledScore(RoutingStrategy strategy, Candidate c, long amount) {
    return value(strategy, c.sampledRate(), amount, c.feeMinor());
  }

  private Candidate best(RoutingStrategy strategy, List<Candidate> eligible) {
    Candidate top = max(eligible, Candidate::score);
    if (strategy != RoutingStrategy.SUCCESS_RATE) return top;
    // 1e-9: a gap of exactly the margin is a tie despite floating-point error
    return eligible.stream()
        .filter(c -> c.score() >= top.score() - config.tieMargin() - 1e-9)
        .findFirst() // sorted by priority
        .orElseThrow();
  }

  /** The highest value; on an exact tie the earlier one, which has the better priority. */
  private static Candidate max(List<Candidate> cs, ToDoubleFunction<Candidate> f) {
    Candidate best = cs.get(0);
    double bestValue = f.applyAsDouble(best);
    for (Candidate c : cs.subList(1, cs.size())) {
      double v = f.applyAsDouble(c);
      if (v > bestValue) {
        best = c;
        bestValue = v;
      }
    }
    return best;
  }

  private String reason(RoutingStrategy strategy, Candidate best, List<Candidate> eligible) {
    if (eligible.size() == 1) return "only eligible gateway";
    if (strategy == RoutingStrategy.COST_AWARE) {
      return String.format(
          Locale.ROOT,
          "best expected value: %.0f minor units at %s success and fee %d",
          best.score(),
          percent(best.successRate()),
          best.feeMinor());
    }
    Candidate top = max(eligible, Candidate::score);
    if (!top.gateway().equals(best.gateway())) {
      return String.format(
          Locale.ROOT,
          "tied with %s (%s against %s): priority decides",
          top.gateway(),
          percent(best.successRate()),
          percent(top.successRate()));
    }
    return "best success rate: " + percent(best.successRate());
  }

  private static String percent(double p) {
    return String.format(Locale.ROOT, "%.1f%%", p * 100);
  }

  private RoutingDecision decision(
      RoutingStrategy strategy,
      Candidate chosen,
      String reason,
      boolean exploration,
      boolean statsAvailable,
      List<Candidate> all) {
    return new RoutingDecision(
        chosen == null ? null : chosen.gateway(),
        strategy,
        reason,
        exploration,
        statsAvailable,
        List.copyOf(all));
  }
}
