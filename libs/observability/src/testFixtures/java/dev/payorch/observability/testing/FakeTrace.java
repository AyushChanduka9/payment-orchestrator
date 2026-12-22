package dev.payorch.observability.testing;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import java.util.UUID;

/**
 * Runs code as if inside a traced request. Tests have no tracing agent, and without one a new span
 * simply carries its parent's ids on, which is enough to see WHICH trace some work belongs to.
 */
public final class FakeTrace {
  public final String traceId = UUID.randomUUID().toString().replace("-", "");

  public void run(Runnable work) {
    SpanContext request =
        SpanContext.create(
            traceId, "00f067aa0ba902b7", TraceFlags.getSampled(), TraceState.getDefault());
    try (var scope = Span.wrap(request).makeCurrent()) {
      work.run();
    }
  }
}
