package dev.payorch.routing;

import static dev.payorch.core.PaymentMethod.CARD;
import static dev.payorch.core.PaymentMethod.NETBANKING;
import static dev.payorch.core.PaymentMethod.UPI;
import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class BankBucketsTest {
  @Test
  void mapsInstrumentsToKnownBanksAndNetworks() {
    assertThat(BankBuckets.of(CARD, "411111")).isEqualTo("nimbus");
    assertThat(BankBuckets.of(CARD, "555555")).isEqualTo("vertex");
    assertThat(BankBuckets.of(CARD, "601100")).isEqualTo("vertex");
    assertThat(BankBuckets.of(UPI, "someone@arkb")).isEqualTo("ARKB");
    assertThat(BankBuckets.of(NETBANKING, "DLTA")).isEqualTo("DLTA");
  }

  @Test
  void merchantInputCannotCreateNewBuckets() {
    assertThat(BankBuckets.of(UPI, "x@made-up-1")).isEqualTo("other");
    assertThat(BankBuckets.of(NETBANKING, "a:b:c")).isEqualTo("other");
    assertThat(BankBuckets.of(UPI, "")).isEqualTo("other");
    assertThat(BankBuckets.of(UPI, null)).isEqualTo("other");
  }
}
