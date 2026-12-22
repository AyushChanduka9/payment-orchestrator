package dev.payorch.routing;

import dev.payorch.core.PaymentMethod;
import java.util.List;
import java.util.Map;

/**
 * Recent gateway results per bucket. Only the gateway's own successes and faults are recorded; a
 * hard decline is the customer's problem and is never passed in.
 */
public interface RoutingStats {
  record Counts(long successes, long faults) {
    public static final Counts NONE = new Counts(0, 0);

    public long total() {
      return successes + faults;
    }
  }

  /** {@code bank}: gateway x method x bank. {@code method}: the coarser gateway x method level. */
  record GatewayCounts(Counts bank, Counts method) {
    public static final GatewayCounts NONE = new GatewayCounts(Counts.NONE, Counts.NONE);
  }

  /** The stats cannot be read right now; the caller must route without them. */
  class Unavailable extends RuntimeException {
    public Unavailable(String message, Throwable cause) {
      super(message, cause);
    }
  }

  void record(String gateway, PaymentMethod method, String bank, boolean success);

  /**
   * Counts for every gateway, read together.
   *
   * @throws Unavailable if the store cannot answer
   */
  Map<String, GatewayCounts> read(List<String> gateways, PaymentMethod method, String bank);

  /** Records nothing and knows nothing. */
  RoutingStats NONE =
      new RoutingStats() {
        @Override
        public void record(String g, PaymentMethod m, String bank, boolean success) {}

        @Override
        public Map<String, GatewayCounts> read(List<String> gs, PaymentMethod m, String bank) {
          return Map.of();
        }
      };
}
