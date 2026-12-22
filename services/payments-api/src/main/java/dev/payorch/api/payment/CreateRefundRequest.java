package dev.payorch.api.payment;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

/**
 * The body of POST /v1/payments/{id}/refunds. The amount is required even for a full refund:
 * "refund everything" would mean different sums at different times.
 */
public record CreateRefundRequest(
    @JsonProperty("amount_minor") @NotNull @Min(1) Long amountMinor) {}
