package dev.payorch.observability;

import static org.assertj.core.api.Assertions.assertThat;

import dev.payorch.observability.testing.FakeTrace;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class TraceSpanTest {
  final FakeTrace request = new FakeTrace();

  String saved() {
    AtomicReference<String> out = new AtomicReference<>();
    request.run(() -> out.set(TraceSpan.currentTraceparent()));
    return out.get();
  }

  @Test
  void withoutTracingThereIsNothingToSaveAndNothingBreaks() {
    assertThat(TraceSpan.currentTraceparent()).isNull();
    try (var span = TraceSpan.resume(null, "step")) {
      span.tag("k", "v");
      assertThat(TraceSpan.currentTraceparent()).isNull();
    }
    try (var span = TraceSpan.resume("not a traceparent", "step")) {
      assertThat(TraceSpan.currentTraceparent()).isNull();
    }
  }

  @Test
  void savedContextIsResumedLaterAndLeftAgain() {
    String saved = saved();
    assertThat(saved).startsWith("00-" + request.traceId + "-").endsWith("-01");
    try (var span = TraceSpan.resume(saved, "step")) {
      assertThat(TraceSpan.currentTraceparent()).contains(request.traceId);
    }
    assertThat(TraceSpan.currentTraceparent()).isNull();
  }

  @Test
  void pollingIsNotRecordedButTheWorkItFindsIs() {
    String saved = saved();
    TraceSpan.unrecorded(() -> {
      assertThat(TraceSpan.currentTraceparent()).endsWith("-00"); // "not sampled"
      try (var span = TraceSpan.resume(saved, "step")) {
        assertThat(TraceSpan.currentTraceparent()).contains(request.traceId).endsWith("-01");
      }
    });
  }

  @Test
  void workCarriedToAnotherThreadStaysInTheTrace() {
    AtomicReference<String> seen = new AtomicReference<>();
    request.run(() -> {
      Thread t =
          Thread.ofVirtual().start(TraceSpan.carry(() -> seen.set(TraceSpan.currentTraceparent())));
      try {
        t.join();
      } catch (InterruptedException e) {
        throw new IllegalStateException(e);
      }
    });
    assertThat(seen.get()).contains(request.traceId);
  }
}
