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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Drives the background money jobs. Each tick is independent and idempotent, and a failure in one
 * never stops the others: every job is simply tried again on its next tick.
 */
class JobScheduler {
  private static final Logger log = LoggerFactory.getLogger(JobScheduler.class);
  private final StatusResolverJob resolver;
  private final RefusalFollowUpJob followUp;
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
    this.resolver = resolver;
    this.followUp = followUp;
    this.refusals = refusals;
    this.sweeper = sweeper;
    this.reversals = reversals;
  }

  @Scheduled(fixedDelayString = "${payorch.resolver.poll-interval:500ms}")
  void resolve() {
    run("status resolver", resolver::runOnce);
  }

  @Scheduled(fixedDelayString = "${payorch.failover.poll-interval:500ms}")
  void followUp() {
    run(
        "refusal follow-up",
        () -> {
          int total = 0;
          for (int n = followUp.runOnce(); n > 0; n = followUp.runOnce()) total += n;
          return total;
        });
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
    run(
        "event consumer",
        () -> {
          int total = 0;
          for (int n = events.runOnce(); n > 0; n = events.runOnce()) total += n;
          return total;
        });
  }

  @Scheduled(fixedDelayString = "${payorch.merchant-webhooks.poll-interval:1s}")
  void tellMerchants() {
    run("merchant webhooks", webhooks::runOnce);
  }

  private void run(String name, java.util.function.IntSupplier job) {
    try {
      TraceSpan.unrecorded(job::getAsInt);
    } catch (RuntimeException e) {
      log.warn("{} tick failed; will retry on the next tick", name, e);
    }
  }
}
