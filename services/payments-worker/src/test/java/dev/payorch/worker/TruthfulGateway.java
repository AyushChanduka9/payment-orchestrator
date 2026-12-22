package dev.payorch.worker;

import dev.payorch.core.GatewayResult;
import dev.payorch.core.StatusAnswer;
import dev.payorch.core.StatusReport;
import dev.payorch.engine.testing.ScriptedGateway;
import dev.payorch.gateway.ChargeCommand;
import dev.payorch.gateway.GatewayClient;
import dev.payorch.gateway.ReversalCommand;
import dev.payorch.gateway.ReversalResult;
import dev.payorch.gateway.SettlementReport;
import java.time.LocalDate;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * A gateway that misbehaves as told but always remembers the truth: which charges really took money
 * and how much was given back. What it SAYS and what it DID are separate on purpose.
 */
final class TruthfulGateway implements GatewayClient {
  static final long FEE = 300;

  enum Charge {
    SUCCESS,
    DECLINED,
    FAILED,
    /** The money was taken but the answer was lost (ghost success). */
    TIMEOUT_CHARGED,
    /** The request never arrived. */
    TIMEOUT_NOT_CHARGED,
    /** The answer is lost, and the money is taken later: until then the status says "pending". */
    TIMEOUT_PENDING,
    /** Says "failed", then takes the money anyway: a double charge if we moved on. */
    FAILED_THEN_CHARGED,
    /** Lost, says "never heard of it", then takes the money anyway. */
    NOT_FOUND_THEN_CHARGED,
    /** Our process dies while the request is on its way. */
    CRASH_NOT_CHARGED,
    /** Our process dies after the money was taken. */
    CRASH_CHARGED
  }

  enum Reversal {
    DONE,
    /** The money went back but the answer was lost: the retry must not give it back twice. */
    DONE_BUT_LOST,
    NOT_DONE,
    WINDOW_CLOSED
  }

  static final class Truth {
    final UUID attempt;
    final String customer;
    final long amount;
    final Charge kind;
    volatile boolean charged;
    final Map<UUID, Long> returned = new ConcurrentHashMap<>();

    Truth(ChargeCommand c, Charge kind) {
      this.attempt = c.attemptId();
      this.customer = c.reference();
      this.amount = c.amount().minor();
      this.kind = kind;
    }

    /** What the customer is out of pocket for this charge. */
    long net() {
      return (charged ? amount : 0) - returned.values().stream().mapToLong(Long::longValue).sum();
    }

    boolean willChargeLater() {
      return !charged
          && (kind == Charge.TIMEOUT_PENDING
              || kind == Charge.FAILED_THEN_CHARGED
              || kind == Charge.NOT_FOUND_THEN_CHARGED);
    }
  }

  private final String name;
  final Map<UUID, Truth> charges = new ConcurrentHashMap<>();
  volatile Supplier<Charge> nextCharge = () -> Charge.SUCCESS;
  volatile Supplier<Reversal> nextReversal = () -> Reversal.DONE;
  volatile Supplier<Boolean> statusWorks = () -> true;

  TruthfulGateway(String name) {
    this.name = name;
  }

  void heal() {
    nextCharge = () -> Charge.SUCCESS;
    nextReversal = () -> Reversal.DONE;
    statusWorks = () -> true;
  }

  Collection<Truth> all() {
    return charges.values();
  }

  @Override
  public String name() {
    return name;
  }

  @Override
  public GatewayResult charge(ChargeCommand c) {
    Truth t = new Truth(c, nextCharge.get());
    if (charges.putIfAbsent(c.attemptId(), t) != null) {
      throw new AssertionError("attempt " + c.attemptId() + " was sent to the gateway twice");
    }
    switch (t.kind) {
      case SUCCESS, TIMEOUT_CHARGED, CRASH_CHARGED -> t.charged = true;
      default -> {}
    }
    return switch (t.kind) {
      case SUCCESS -> new GatewayResult.Success("ref-" + c.attemptId(), FEE);
      case DECLINED -> new GatewayResult.Declined("insufficient_funds");
      case FAILED, FAILED_THEN_CHARGED ->
          new GatewayResult.Failed(GatewayResult.Failed.Kind.SOFT, "gateway_error");
      case TIMEOUT_CHARGED, TIMEOUT_NOT_CHARGED, TIMEOUT_PENDING, NOT_FOUND_THEN_CHARGED ->
          new GatewayResult.Unknown("timeout");
      case CRASH_CHARGED, CRASH_NOT_CHARGED -> throw new ScriptedGateway.ProcessCrash();
    };
  }

  @Override
  public StatusReport status(UUID attempt) {
    if (!statusWorks.get()) return StatusReport.of(StatusAnswer.UNAVAILABLE);
    Truth t = charges.get(attempt);
    if (t != null && t.charged) {
      return new StatusReport(StatusAnswer.SUCCEEDED, "ref-" + attempt, FEE);
    }
    if (t == null) return StatusReport.of(StatusAnswer.NOT_FOUND);
    return StatusReport.of(
        switch (t.kind) {
          case DECLINED -> StatusAnswer.DECLINED;
          case FAILED, FAILED_THEN_CHARGED -> StatusAnswer.FAILED;
          case TIMEOUT_PENDING -> StatusAnswer.PENDING;
          default -> StatusAnswer.NOT_FOUND;
        });
  }

  private ReversalResult giveBack(ReversalCommand c, Reversal how) {
    Truth t = charges.get(c.chargeId());
    if (t == null || !t.charged) {
      throw new AssertionError("asked to return money that was never taken: " + c.chargeId());
    }
    if (how == Reversal.NOT_DONE) return new ReversalResult.Unknown("timeout");
    t.returned.putIfAbsent(c.reversalId(), c.amountMinor()); // same id, same reversal
    if (t.net() < 0) throw new AssertionError("returned more than was taken: " + c.chargeId());
    return how == Reversal.DONE_BUT_LOST
        ? new ReversalResult.Unknown("timeout")
        : new ReversalResult.Done("rev");
  }

  @Override
  public ReversalResult refund(ReversalCommand c) {
    Reversal how = nextReversal.get();
    return giveBack(c, how == Reversal.WINDOW_CLOSED ? Reversal.DONE : how);
  }

  @Override
  public ReversalResult voidCharge(ReversalCommand c) {
    Reversal how = nextReversal.get();
    return how == Reversal.WINDOW_CLOSED ? new ReversalResult.WindowClosed() : giveBack(c, how);
  }

  @Override
  public SettlementReport settlement(LocalDate date) {
    throw new UnsupportedOperationException();
  }
}
