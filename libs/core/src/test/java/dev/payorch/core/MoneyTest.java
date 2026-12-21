package dev.payorch.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class MoneyTest {

  @Test
  void addsAndSubtractsInMinorUnits() {
    Money a = Money.of(10_050, "INR");
    assertThat(a.plus(Money.of(250, "INR"))).isEqualTo(Money.of(10_300, "INR"));
    assertThat(a.minus(Money.of(50, "INR"))).isEqualTo(Money.of(10_000, "INR"));
  }

  @Test
  void refusesToMixCurrencies() {
    assertThatThrownBy(() -> Money.of(1, "INR").plus(Money.of(1, "USD")))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void overflowFailsLoudlyInsteadOfWrappingAround() {
    assertThatThrownBy(() -> Money.of(Long.MAX_VALUE, "INR").plus(Money.of(1, "INR")))
        .isInstanceOf(ArithmeticException.class);
  }

  @Test
  void cannotBeNegativeOrHaveAnInvalidCurrency() {
    assertThatThrownBy(() -> Money.of(-1, "INR")).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> Money.of(5, "inr")).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> Money.of(5, "RUPEE")).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> Money.of(1, "INR").minus(Money.of(2, "INR")))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
