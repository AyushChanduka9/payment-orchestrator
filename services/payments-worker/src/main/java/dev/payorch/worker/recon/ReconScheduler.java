package dev.payorch.worker.recon;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/** Checks every 15 minutes whether a finished day still has to be reconciled. */
public class ReconScheduler {
  private static final Logger log = LoggerFactory.getLogger(ReconScheduler.class);
  private final ReconJob job;

  public ReconScheduler(ReconJob job) {
    this.job = job;
  }

  @Scheduled(fixedDelayString = "${payorch.recon.poll-interval:15m}")
  void tick() {
    try {
      job.runDue();
    } catch (RuntimeException e) {
      log.warn("reconciliation tick failed; will retry on the next tick", e);
    }
  }
}
