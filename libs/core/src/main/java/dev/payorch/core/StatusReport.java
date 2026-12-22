package dev.payorch.core;

/**
 * A status API reply: the verdict, plus what the ledger needs if the charge turns out to be real.
 *
 * @param gatewayRef null if the gateway did not say
 * @param feeMinor null if the gateway did not say
 */
public record StatusReport(StatusAnswer answer, String gatewayRef, Long feeMinor) {
  public static StatusReport of(StatusAnswer answer) {
    return new StatusReport(answer, null, null);
  }
}
