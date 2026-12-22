package dev.payorch.routing;

/** One gateway's terms for one method and currency. Lower {@code priority} is preferred. */
public record GatewayOption(
    String gateway, int priority, boolean enabled, int feeBps, long feeFixedMinor) {

  /** Fee in minor units, rounded half up. */
  public long feeMinor(long amountMinor) {
    return Math.floorDiv(Math.addExact(Math.multiplyExact(amountMinor, feeBps), 5_000L), 10_000L)
        + feeFixedMinor;
  }
}
