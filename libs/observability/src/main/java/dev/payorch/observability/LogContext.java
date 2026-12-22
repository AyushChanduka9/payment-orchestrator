package dev.payorch.observability;

import io.opentelemetry.api.trace.Span;
import java.util.UUID;
import org.slf4j.MDC;

/**
 * Puts {@code payment_id} and {@code attempt_id} on the logging context so that every log line
 * (and, via the OpenTelemetry agent's MDC bridge, every trace correlation) carries them.
 *
 * <p>Use in try-with-resources so the keys are always removed, even when the code throws. Virtual
 * threads are not pooled, but platform worker threads are, and a leaked key would label unrelated
 * work.
 */
public final class LogContext implements AutoCloseable {

  public static final String PAYMENT_ID = "payment_id";
  public static final String ATTEMPT_ID = "attempt_id";

  private final String previousPaymentId;
  private final String previousAttemptId;

  private LogContext(UUID paymentId, UUID attemptId) {
    this.previousPaymentId = MDC.get(PAYMENT_ID);
    this.previousAttemptId = MDC.get(ATTEMPT_ID);
    put(PAYMENT_ID, paymentId);
    put(ATTEMPT_ID, attemptId);
  }

  public static LogContext forPayment(UUID paymentId) {
    return new LogContext(paymentId, null);
  }

  public static LogContext forAttempt(UUID paymentId, UUID attemptId) {
    return new LogContext(paymentId, attemptId);
  }

  @Override
  public void close() {
    restore(PAYMENT_ID, previousPaymentId);
    restore(ATTEMPT_ID, previousAttemptId);
  }

  private static void put(String key, UUID value) {
    if (value != null) {
      MDC.put(key, value.toString());
      Span.current().setAttribute(key, value.toString()); // so traces can be found by payment
    }
  }

  private static void restore(String key, String previous) {
    if (previous == null) {
      MDC.remove(key);
    } else {
      MDC.put(key, previous);
    }
  }
}
