package dev.payorch.observability;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.context.propagation.TextMapGetter;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * A span around one step of a payment. Use in try-with-resources.
 *
 * <p>A payment outlives its request: the worker may settle it a minute later, in another process.
 * So the request's trace context ({@link #currentTraceparent}) is stored with the attempt and the
 * outbox event, and later work {@link #resume}s it. One trace then tells the whole story.
 */
public final class TraceSpan implements AutoCloseable {
  private static final W3CTraceContextPropagator W3C = W3CTraceContextPropagator.getInstance();
  private static final String TRACEPARENT = "traceparent";
  private static final TextMapGetter<Map<String, String>> GETTER =
      new TextMapGetter<>() {
        @Override
        public Iterable<String> keys(Map<String, String> m) {
          return m.keySet();
        }

        @Override
        public String get(Map<String, String> m, String key) {
          return m == null ? null : m.get(key);
        }
      };

  private final Span span;
  private final Scope scope;

  private TraceSpan(String name, Context parent) {
    this.span =
        GlobalOpenTelemetry.getTracer("dev.payorch")
            .spanBuilder(name)
            .setParent(parent)
            .startSpan();
    this.scope = parent.with(span).makeCurrent();
  }

  /** A step of whatever is being traced now. */
  public static TraceSpan start(String name) {
    return new TraceSpan(name, Context.current());
  }

  /** A later step of the trace saved in {@code traceparent}, or a new trace if there is none. */
  public static TraceSpan resume(String traceparent, String name) {
    Context parent =
        traceparent == null
            ? Context.root()
            : W3C.extract(Context.root(), Map.of(TRACEPARENT, traceparent), GETTER);
    return new TraceSpan(name, parent);
  }

  /** What to store so that later work can {@link #resume} this trace; null when not tracing. */
  public static String currentTraceparent() {
    Map<String, String> headers = new HashMap<>();
    W3C.inject(Context.current(), headers, Map::put);
    return headers.get(TRACEPARENT);
  }

  /**
   * Runs a polling job without recording it. The jobs query the database several times a second
   * whether or not there is work; traced, they would bury the payments. Work that they find is
   * recorded, because {@link #resume} leaves this context.
   */
  public static void unrecorded(Runnable poll) {
    SpanContext notSampled =
        SpanContext.create(
            "00000000000000000000000000000001",
            "0000000000000001",
            TraceFlags.getDefault(),
            TraceState.getDefault());
    try (Scope ignored = Context.root().with(Span.wrap(notSampled)).makeCurrent()) {
      poll.run();
    }
  }

  /** {@code work}, which still belongs to the current trace when it runs on another thread. */
  public static Runnable carry(Runnable work) {
    return Context.current().wrap(work);
  }

  public TraceSpan payment(UUID paymentId) {
    return tag(LogContext.PAYMENT_ID, paymentId.toString());
  }

  public TraceSpan attempt(UUID attemptId) {
    return tag(LogContext.ATTEMPT_ID, attemptId.toString());
  }

  public TraceSpan tag(String key, String value) {
    span.setAttribute(key, value);
    return this;
  }

  public void failed(Throwable e) {
    span.recordException(e);
    span.setStatus(StatusCode.ERROR);
  }

  @Override
  public void close() {
    scope.close();
    span.end();
  }
}
