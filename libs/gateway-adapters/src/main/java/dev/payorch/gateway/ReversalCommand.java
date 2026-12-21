package dev.payorch.gateway;

import java.util.UUID;

/**
 * Undo a charge. {@code reversalId} is the gateway idempotency key, so retrying a reversal whose
 * answer we lost can never reverse twice.
 */
public record ReversalCommand(UUID reversalId, UUID chargeId, long amountMinor) {}
