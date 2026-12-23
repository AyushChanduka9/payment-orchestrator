package dev.payorch.worker;

import static dev.payorch.engine.testing.PostgresTestBase.MERCHANT;
import static org.assertj.core.api.Assertions.assertThat;

import dev.payorch.core.AttemptOutcome;
import dev.payorch.core.PaymentState;
import dev.payorch.core.UuidV7Generator;
import dev.payorch.engine.ApplyResult;
import dev.payorch.engine.FailoverWaitConfig;
import dev.payorch.engine.FailoverWaitConfig.Mode;
import dev.payorch.engine.InvariantChecker;
import dev.payorch.engine.OutcomeReport;
import dev.payorch.engine.PaymentRepository;
import dev.payorch.engine.RefundRepository;
import dev.payorch.engine.testing.ScriptedGateway.ProcessCrash;
import dev.payorch.worker.TruthfulGateway.Charge;
import dev.payorch.worker.TruthfulGateway.Reversal;
import dev.payorch.worker.TruthfulGateway.Truth;
import dev.payorch.worker.resolver.RefusalFollowUpJob;
import dev.payorch.worker.resolver.ResolverConfig;
import dev.payorch.worker.resolver.StatusResolverJob;
import dev.payorch.worker.reversal.RefundExecutor;
import dev.payorch.worker.reversal.ReversalConfig;
import dev.payorch.worker.reversal.ReversalExecutor;
import dev.payorch.worker.sweeper.PaymentSweeper;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.Tuple;

/**
 * Random histories against the real driver, outcome gate, resolver, sweeper, refund and reversal
 * executors and a real Postgres. Gateways lie, answers get lost, our process dies before and after
 * the money moves, webhooks come late, twice and in the wrong order, and workers run in parallel.
 *
 * <p>Whatever happened, once things calm down: no invariant is broken, and every customer has paid
 * exactly what we say they paid, measured at the gateways and not in our own tables.
 *
 * <p>More histories: {@code ./gradlew :services:payments-worker:integrationTest --tests
 * '*MoneyPropertyIT' -PpropertyTries=2000}
 */
class MoneyPropertyIT {

  sealed interface Step {}

  /** {@code diesFirst}: the process is gone right after accepting the payment. */
  record Pay(long amount, boolean diesFirst) implements Step {}

  /**
   * The gateway reports on a charge.
   *
   * @param completes a charge that was going to happen later happens now
   * @param stale the report is the OLD one ("failed"), overtaken by the truth
   */
  record Webhook(int which, int copies, boolean completes, boolean stale) implements Step {}

  record Refund(int which, int percent) implements Step {}

  record TimePasses(int seconds) implements Step {}

  enum Job implements Step {
    RESOLVE,
    SWEEP,
    REVERSE,
    REFUND,
    FOLLOW_UP,
    /** All of them at once, next to webhooks for every charge. */
    EVERYTHING_AT_ONCE
  }

  @Provide
  Arbitrary<Step> steps() {
    Arbitrary<Boolean> maybe = Arbitraries.of(true, false);
    Arbitrary<Integer> any = Arbitraries.integers().between(0, 100);
    Arbitrary<Step> pay =
        Combinators.combine(
                Arbitraries.longs().between(1, 100_000), Arbitraries.of(true, false, false, false))
            .as(Pay::new);
    Arbitrary<Step> webhook =
        Combinators.combine(any, Arbitraries.integers().between(1, 2), maybe, maybe)
            .as(Webhook::new);
    Arbitrary<Step> refund =
        Combinators.combine(any, Arbitraries.of(1, 30, 50, 100)).as(Refund::new);
    Arbitrary<Step> time = Arbitraries.of(3, 20, 70).map(TimePasses::new);
    Arbitrary<Step> job = Arbitraries.of(Job.values());
    return Arbitraries.frequencyOf(
        Tuple.of(3, pay),
        Tuple.of(2, webhook),
        Tuple.of(2, refund),
        Tuple.of(1, time),
        Tuple.of(3, job));
  }

  @Provide
  Arbitrary<Charge> charges() {
    return Arbitraries.of(Charge.values());
  }

  @Provide
  Arbitrary<Reversal> reversals() {
    return Arbitraries.of(Reversal.values());
  }

  @Property
  void whateverHappens_everyCustomerPaidExactlyWhatWeSay(
      @ForAll("histories") List<Step> history,
      @ForAll("chargeLists") List<Charge> charges,
      @ForAll("reversalLists") List<Reversal> reversals,
      @ForAll("statusLists") List<Boolean> statusWorks,
      @ForAll("waits") FailoverWaitConfig waits)
      throws Exception {
    World w = new World(charges, reversals, statusWorks, waits);
    w.pay(new Pay(10_000, false)); // so that even the shortest history has a payment in it
    for (Step s : history) w.run(s);
    w.calmDown();
    w.check();
  }

  /** Every history can also happen while refusals are doubted (D-079). */
  @Provide
  Arbitrary<FailoverWaitConfig> waits() {
    return Arbitraries.of(
        FailoverWaitConfig.of(Mode.OFF, 0),
        FailoverWaitConfig.of(Mode.FIXED, 0),
        FailoverWaitConfig.of(Mode.FIXED, 10),
        FailoverWaitConfig.of(Mode.LEARNED, 0));
  }

  @Provide
  Arbitrary<List<Step>> histories() {
    return steps().list().ofMinSize(3).ofMaxSize(25);
  }

  @Provide
  Arbitrary<List<Charge>> chargeLists() {
    return charges().list().ofMinSize(1).ofMaxSize(12);
  }

  @Provide
  Arbitrary<List<Reversal>> reversalLists() {
    return reversals().list().ofMinSize(1).ofMaxSize(5);
  }

  @Provide
  Arbitrary<List<Boolean>> statusLists() {
    return Arbitraries.of(true, false).list().ofMinSize(1).ofMaxSize(5);
  }

  /** One engine, three gateways and everything needed to make them misbehave. */
  static final class World {
    final List<TruthfulGateway> gateways =
        List.of(
            new TruthfulGateway("alpha"),
            new TruthfulGateway("beta"),
            new TruthfulGateway("gamma"));
    final WorkerTestEnv env;
    // Never give up here: running out of tries is a different test (it needs a human).
    final ReversalConfig patient =
        new ReversalConfig(
            Duration.ofSeconds(60), Duration.ofSeconds(2), Duration.ofSeconds(10), 1_000, 20);
    final StatusResolverJob resolver;
    final RefusalFollowUpJob followUp;
    final PaymentSweeper sweeper;
    final ReversalExecutor reverser;
    final RefundExecutor refunder;
    final RefundRepository refunds;
    final List<UUID> payments = new ArrayList<>();

    World(
        List<Charge> charges,
        List<Reversal> reversals,
        List<Boolean> statusWorks,
        FailoverWaitConfig waits) {
      env =
          new WorkerTestEnv(
              Map.of("alpha", gateways.get(0), "beta", gateways.get(1), "gamma", gateways.get(2)),
              waits);
      resolver =
          new StatusResolverJob(
              env.jdbc,
              env.tx,
              env.payments,
              env.applier,
              env.driver,
              env.clients,
              ResolverConfig.defaults(),
              new Random(1));
      followUp =
          new RefusalFollowUpJob(env.jdbc, env.tx, env.applier, env.clients, env.refusals, 20);
      sweeper =
          new PaymentSweeper(
              env.jdbc, env.driver, Duration.ofSeconds(15), 20, Duration.ofSeconds(10));
      reverser = new ReversalExecutor(env.jdbc, env.tx, env.clients, patient, new Random(2));
      refunder = new RefundExecutor(env.jdbc, env.tx, env.clients, patient, new Random(3));
      refunds = new RefundRepository(env.jdbc);
      Supplier<Charge> c = inTurn(charges);
      Supplier<Reversal> r = inTurn(reversals);
      Supplier<Boolean> s = inTurn(statusWorks);
      for (TruthfulGateway g : gateways) {
        g.nextCharge = c;
        g.nextReversal = r;
        g.statusWorks = s;
      }
    }

    static <T> Supplier<T> inTurn(List<T> values) {
      AtomicInteger i = new AtomicInteger();
      return () -> values.get(i.getAndIncrement() % values.size());
    }

    void run(Step step) throws Exception {
      switch (step) {
        case Pay p -> pay(p);
        case Webhook h -> webhook(h);
        case Refund r -> refund(r);
        case TimePasses t -> env.pass(t.seconds());
        case Job j -> job(j);
      }
    }

    void pay(Pay p) {
      UUID id = UuidV7Generator.generate();
      env.payments.insertPayment(
          id,
          MERCHANT,
          new PaymentRepository.NewPayment(
              p.amount(), "INR", "card", "411111", id.toString(), null));
      payments.add(id);
      if (!p.diesFirst()) mayDie(() -> env.driver.drive(id, 10_000));
    }

    List<Truth> truths() {
      return gateways.stream()
          .flatMap(g -> g.all().stream())
          .sorted(Comparator.comparing(t -> t.attempt))
          .toList();
    }

    void webhook(Webhook h) {
      List<Truth> all = truths();
      if (all.isEmpty()) return;
      Truth t = all.get(h.which() % all.size());
      if (h.completes() && t.willChargeLater()) t.charged = true;
      for (int i = 0; i < h.copies(); i++) deliver(t, h.stale());
    }

    void deliver(Truth t, boolean stale) {
      boolean saidFailed = t.kind == Charge.FAILED || t.kind == Charge.FAILED_THEN_CHARGED;
      AttemptOutcome says;
      if (t.charged && !(stale && saidFailed)) says = AttemptOutcome.SUCCEEDED;
      else if (saidFailed) says = AttemptOutcome.FAILED;
      else if (t.kind == Charge.DECLINED) says = AttemptOutcome.DECLINED;
      else return; // nothing happened there, so there is nothing to report
      ApplyResult result =
          env.applier.applyAttemptOutcome(
              t.attempt,
              new OutcomeReport(says, "ref-" + t.attempt, TruthfulGateway.FEE, null, "webhook"));
      if (result.kind() == ApplyResult.Kind.APPLIED
          && result.paymentState() == PaymentState.ROUTING) {
        mayDie(() -> env.driver.drive(UUID.fromString(t.customer), 10_000));
      }
    }

    void refund(Refund r) {
      List<UUID> captured =
          payments.stream().filter(p -> env.paymentState(p).equals("captured")).toList();
      if (captured.isEmpty()) return;
      UUID id = captured.get(r.which() % captured.size());
      long amount = env.payments.find(id).orElseThrow().amountMinor();
      env.tx.execute(st -> refunds.request(id, Math.max(1, amount * r.percent() / 100)));
    }

    void job(Job j) throws Exception {
      switch (j) {
        case RESOLVE -> mayDie(resolver::runOnce);
        case SWEEP -> mayDie(sweeper::runOnce);
        case REVERSE -> mayDie(reverser::runOnce);
        case REFUND -> mayDie(refunder::runOnce);
        case FOLLOW_UP -> mayDie(followUp::runOnce);
        case EVERYTHING_AT_ONCE -> {
          List<Runnable> all = new ArrayList<>();
          for (int i = 0; i < 2; i++) {
            all.add(resolver::runOnce);
            all.add(sweeper::runOnce);
            all.add(reverser::runOnce);
            all.add(refunder::runOnce);
            all.add(followUp::runOnce);
            all.add(() -> truths().forEach(t -> deliver(t, false)));
          }
          try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> running = new ArrayList<>();
            for (Runnable r : all) running.add(threads.submit(() -> mayDie(r)));
            for (Future<?> f : running) {
              try {
                f.get();
              } catch (ExecutionException e) {
                throw new AssertionError("a parallel job failed", e.getCause());
              }
            }
          }
        }
      }
    }

    static void mayDie(Runnable work) {
      try {
        work.run();
      } catch (ProcessCrash e) {
        // That process is gone; whatever it had committed stays.
      }
    }

    /**
     * Every promised charge happens and every webhook arrives, but late: the workers go first, so
     * that they cannot rely on a webhook to correct them. The gateways recover only after a few
     * rounds, so lost answers are retried against gateways that still lose answers.
     */
    void calmDown() throws Exception {
      for (int round = 0; round < 40; round++) {
        if (round == 4) gateways.forEach(TruthfulGateway::heal);
        env.pass(400); // longer than every backoff, lease and recheck
        for (Job j : List.of(Job.SWEEP, Job.RESOLVE, Job.FOLLOW_UP, Job.REVERSE, Job.REFUND))
          job(j);
        for (Truth t : truths()) {
          if (t.willChargeLater()) t.charged = true;
          deliver(t, false);
        }
        if (round > 4 && openWork() == 0) return;
      }
      throw new AssertionError("still not settled: " + openWork() + " open items");
    }

    int openWork() {
      return env.jdbc.queryForObject(
          "SELECT (SELECT count(*) FROM payments WHERE state NOT IN"
              + " ('captured', 'failed', 'refunded', 'needs_review'))"
              + " + (SELECT count(*) FROM reversals WHERE state = 'pending')"
              + " + (SELECT count(*) FROM refunds WHERE state = 'pending')",
          Integer.class);
    }

    void check() {
      assertThat(new InvariantChecker(env.jdbc).check()).isEmpty();
      for (UUID id : payments) {
        List<Truth> mine = truths().stream().filter(t -> t.customer.equals(id.toString())).toList();
        String state = env.paymentState(id);
        long amount = env.payments.find(id).orElseThrow().amountMinor();
        long refunded =
            env.jdbc.queryForObject(
                "SELECT coalesce(sum(amount_minor), 0) FROM refunds"
                    + " WHERE payment_id = ? AND state = 'succeeded'",
                Long.class,
                id);
        long paid = mine.stream().mapToLong(Truth::net).sum();
        assertThat(paid)
            .as("what the customer of a %s payment paid", state)
            .isEqualTo(state.equals("captured") ? amount - refunded : 0);
        // Two charges are only possible when a gateway first told us "not charged" and then did.
        assertThat(
                mine.stream()
                    .filter(t -> t.charged)
                    .filter(t -> t.kind != Charge.FAILED_THEN_CHARGED)
                    .filter(t -> t.kind != Charge.NOT_FOUND_THEN_CHARGED))
            .as("charges by gateways that never denied it: a failover before confirmation?")
            .hasSizeLessThanOrEqualTo(1);
      }
    }
  }
}
