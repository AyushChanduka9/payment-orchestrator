package dev.payorch.worker;

import dev.payorch.worker.resolver.StatusResolverJob;
import dev.payorch.worker.reversal.ReversalExecutor;
import dev.payorch.worker.sweeper.PaymentSweeper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Drives the three recovery jobs. Each tick is independent and idempotent, and a failure in one
 * never stops the others: every job is simply tried again on its next tick.
 */
class JobScheduler {
  private static final Logger log = LoggerFactory.getLogger(JobScheduler.class);
  private final StatusResolverJob resolver;
  private final PaymentSweeper sweeper;
  private final ReversalExecutor reversals;

  JobScheduler(StatusResolverJob resolver, PaymentSweeper sweeper, ReversalExecutor reversals) {
    this.resolver = resolver;
    this.sweeper = sweeper;
    this.reversals = reversals;
  }

  @Scheduled(fixedDelayString = "${payorch.resolver.poll-interval:500ms}")
  void resolve() {
    run("status resolver", resolver::runOnce);
  }

  @Scheduled(fixedDelayString = "${payorch.sweeper.poll-interval:5s}")
  void sweep() {
    run("payment sweeper", sweeper::runOnce);
  }

  @Scheduled(fixedDelayString = "${payorch.reversal.poll-interval:1s}")
  void reverse() {
    run("reversal executor", reversals::runOnce);
  }

  private void run(String name, java.util.function.IntSupplier job) {
    try {
      job.getAsInt();
    } catch (RuntimeException e) {
      log.warn("{} tick failed; will retry on the next tick", name, e);
    }
  }
}
