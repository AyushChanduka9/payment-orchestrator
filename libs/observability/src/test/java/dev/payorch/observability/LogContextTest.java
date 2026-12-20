package dev.payorch.observability;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

class LogContextTest {

  @Test
  void setsAndRemovesKeys() {
    UUID payment = UUID.randomUUID();
    UUID attempt = UUID.randomUUID();
    try (var ignored = LogContext.forAttempt(payment, attempt)) {
      assertThat(MDC.get(LogContext.PAYMENT_ID)).isEqualTo(payment.toString());
      assertThat(MDC.get(LogContext.ATTEMPT_ID)).isEqualTo(attempt.toString());
    }
    assertThat(MDC.get(LogContext.PAYMENT_ID)).isNull();
    assertThat(MDC.get(LogContext.ATTEMPT_ID)).isNull();
  }

  @Test
  void nestedContextRestoresOuterValues() {
    UUID outer = UUID.randomUUID();
    UUID attempt = UUID.randomUUID();
    try (var ignored = LogContext.forPayment(outer)) {
      try (var inner = LogContext.forAttempt(outer, attempt)) {
        assertThat(MDC.get(LogContext.ATTEMPT_ID)).isEqualTo(attempt.toString());
      }
      assertThat(MDC.get(LogContext.PAYMENT_ID)).isEqualTo(outer.toString());
      assertThat(MDC.get(LogContext.ATTEMPT_ID)).isNull();
    }
  }

  @Test
  void keysAreRemovedWhenBodyThrows() {
    try {
      try (var ignored = LogContext.forPayment(UUID.randomUUID())) {
        throw new IllegalStateException("boom");
      }
    } catch (IllegalStateException expected) {
      // expected
    }
    assertThat(MDC.get(LogContext.PAYMENT_ID)).isNull();
  }
}
