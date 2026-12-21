package dev.payorch.routing;

import dev.payorch.core.PaymentMethod;

/** Where the payment flow reports how each gateway call went. */
public interface GatewayHealth {
  /**
   * A gateway fault (error, timeout, definite failure) is {@code failure = true}; a decline is not
   * one.
   */
  void record(String gateway, PaymentMethod method, boolean failure);

  /** Take the gateway out of rotation for this method (config error). */
  void trip(String gateway, PaymentMethod method);

  GatewayHealth NONE =
      new GatewayHealth() {
        @Override
        public void record(String gateway, PaymentMethod method, boolean failure) {}

        @Override
        public void trip(String gateway, PaymentMethod method) {}
      };
}
