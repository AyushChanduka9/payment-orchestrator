package dev.payorch.api.payment;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.Map;

/** The body of POST /v1/payments. Unknown fields are rejected (see PaymentsController). */
public record CreatePaymentRequest(
    @JsonProperty("amount_minor") @NotNull @Min(1) @Max(100_000_000_00L) Long amountMinor,
    @NotNull @Pattern(regexp = "[A-Z]{3}") String currency,
    @NotNull @Pattern(regexp = "card|upi|netbanking") String method,
    @NotBlank @Size(max = 64) String instrument,
    @JsonProperty("customer_ref") @NotBlank @Size(max = 64) String customerRef,
    Map<String, String> metadata) {}
