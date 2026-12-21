package dev.payorch.gateway;

import dev.payorch.core.Money;
import dev.payorch.core.PaymentMethod;
import java.util.UUID;

/**
 * One attempt to charge. {@code attemptId} is sent as the gateway's idempotency key, so repeating
 * the same command on the same gateway can never charge twice. {@code reference} is the merchant's
 * own reference (the payment's customer_ref).
 */
public record ChargeCommand(
    UUID attemptId, Money amount, PaymentMethod method, String instrument, String reference) {}
