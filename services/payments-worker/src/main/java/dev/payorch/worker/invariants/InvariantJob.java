package dev.payorch.worker.invariants;

import dev.payorch.engine.InvariantChecker;
import dev.payorch.engine.InvariantChecker.Violation;
import dev.payorch.observability.TraceSpan;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/** Checks the invariants once a minute. It reports and never repairs: a violation is a bug. */
public class InvariantJob {
  private static final Logger log = LoggerFactory.getLogger(InvariantJob.class);
  private static final int LOGGED = 20;

  private final InvariantChecker checker;

  /** NaN = never checked, or the check itself failed. Zero would claim that all is well. */
  private volatile double violations = Double.NaN;

  public InvariantJob(InvariantChecker checker, MeterRegistry registry) {
    this.checker = checker;
    Gauge.builder("invariant.violations", this, j -> j.violations)
        .description("Rows that break an invariant, at the last check")
        .strongReference(true)
        .register(registry);
  }

  @Scheduled(
      initialDelayString = "${payorch.invariants.interval:60s}",
      fixedDelayString = "${payorch.invariants.interval:60s}")
  void tick() {
    try {
      TraceSpan.unrecorded(this::runOnce);
    } catch (RuntimeException e) {
      log.warn("invariant check failed to run; will retry on the next tick", e);
    }
  }

  public List<Violation> runOnce() {
    try {
      List<Violation> found = checker.check();
      violations = found.size();
      // Also when it is zero: CloudWatch raises an alarm if this line stops coming.
      log.atInfo()
          .addKeyValue("invariant_violations", found.size())
          .log("invariants checked, {} violations", found.size());
      found.stream()
          .limit(LOGGED)
          .forEach(v -> log.error("INVARIANT VIOLATED: {}: {}", v.name(), v.detail()));
      return found;
    } catch (RuntimeException e) {
      violations = Double.NaN;
      throw e;
    }
  }
}
