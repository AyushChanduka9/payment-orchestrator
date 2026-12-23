package dev.payorch.worker;

import dev.payorch.engine.RefusalBook;
import dev.payorch.observability.TraceSpan;
import dev.payorch.worker.merchant.MerchantWebhookConsumer;
import dev.payorch.worker.merchant.MerchantWebhookSender;
import dev.payorch.worker.resolver.RefusalFollowUpJob;
import dev.payorch.worker.resolver.StatusResolverJob;
import dev.payorch.worker.reversal.RefundExecutor;
import dev.payorch.worker.reversal.ReversalExecutor;
import dev.payorch.worker.sweeper.PaymentSweeper;
import java.util.function.IntSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Drives the background money jobs. Each tick is independent and idempotent, and a failure in one
 * never stops the others: every job is simply tried again on its next tick.
 */
class JobScheduler {
  private static final Logger log = LoggerFactory.getLogger(JobScheduler.class);
  private static final int ROUNDS_AT_ONCE = 8;

  private final Rounds resolverRounds;
  private final Rounds followUpRounds;
  private final RefusalBook refusals;
  private final PaymentSweeper sweeper;
  private final ReversalExecutor reversals;
  private final RefundExecutor refunds;
  private final MerchantWebhookConsumer events;
  private final MerchantWebhookSender webhooks;

  JobScheduler(
      StatusResolverJob resolver,
      RefusalFollowUpJob followUp,
      RefusalBook refusals,
      PaymentSweeper sweeper,
      ReversalExecutor reversals,
      RefundExecutor refunds,
      MerchantWebhookConsumer events,
      MerchantWebhookSender webhooks) {
    this.events = events;
    this.webhooks = webhooks;
    this.refunds = refunds;
    this.resolverRounds =
        new Rounds(ROUNDS_AT_ONCE, () -> run("status resolver", resolver::runOnce));
    this.followUpRounds =
        new Rounds(ROUNDS_AT_ONCE, () -> run("refusal follow-up", followUp::runOnce));
    this.refusals = refusals;
    this.sweeper = sweeper;
    this.reversals = reversals;
  }

  @Scheduled(fixedDelayString = "${payorch.resolver.poll-interval:500ms}")
  void resolve() {
    resolverRounds.start();
  }

  @Scheduled(fixedDelayString = "${payorch.failover.poll-interval:500ms}")
  void followUp() {
    followUpRounds.start();
  }

  @Scheduled(fixedDelayString = "${payorch.failover.change-interval:5s}")
  void noticeChangedGateways() {
    run("evidence check", refusals::forgetOutdatedEvidence);
  }

  @Scheduled(fixedDelayString = "${payorch.sweeper.poll-interval:5s}")
  void sweep() {
    run("payment sweeper", sweeper::runOnce);
  }

  @Scheduled(fixedDelayString = "${payorch.reversal.poll-interval:1s}")
  void reverse() {
    run("reversal executor", reversals::runOnce);
  }

  @Scheduled(fixedDelayString = "${payorch.refund.poll-interval:1s}")
  void refund() {
    run("refund executor", refunds::runOnce);
  }

  @Scheduled(fixedDelayString = "${payorch.merchant-webhooks.queue-interval:200ms}")
  void takeEvents() {
    run("event consumer", () -> Rounds.untilNothingIsDue(events::runOnce));
  }

  @Scheduled(fixedDelayString = "${payorch.merchant-webhooks.poll-interval:1s}")
  void tellMerchants() {
    run("merchant webhooks", webhooks::runOnce);
  }

  /** How much was done; 0 after a failure. */
  private int run(String name, IntSupplier job) {
    try {
      int[] done = new int[1];
      TraceSpan.unrecorded(() -> done[0] = job.getAsInt());
      return done[0];
    } catch (RuntimeException e) {
      log.warn("{} tick failed; will retry on the next tick", name, e);
      return 0;
    }
  }
}
