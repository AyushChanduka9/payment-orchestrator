package dev.payorch.core;

public final class FailureClassifier {
  private FailureClassifier() {}

  public static FailureAction classify(GatewayResult result) {
    return switch (result) {
      case GatewayResult.Success s -> FailureAction.DONE;
      case GatewayResult.Declined d -> FailureAction.STOP;
      case GatewayResult.Unknown u -> FailureAction.RESOLVE;
      case GatewayResult.Failed f ->
          f.kind() == GatewayResult.Failed.Kind.CONFIG
              ? FailureAction.FAILOVER_AND_DISABLE
              : FailureAction.FAILOVER;
    };
  }
}
