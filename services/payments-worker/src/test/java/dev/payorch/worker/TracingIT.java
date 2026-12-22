package dev.payorch.worker;

import static dev.payorch.engine.testing.PostgresTestBase.JDBC;
import static dev.payorch.engine.testing.PostgresTestBase.MERCHANT;
import static org.assertj.core.api.Assertions.assertThat;

import dev.payorch.core.GatewayResult;
import dev.payorch.core.StatusAnswer;
import dev.payorch.core.StatusReport;
import dev.payorch.core.UuidV7Generator;
import dev.payorch.engine.PaymentRepository;
import dev.payorch.observability.TraceSpan;
import dev.payorch.observability.testing.FakeTrace;
import dev.payorch.queue.Queue;
import dev.payorch.worker.outbox.OutboxPublisher;
import dev.payorch.worker.resolver.ResolverConfig;
import dev.payorch.worker.resolver.StatusResolverJob;
import dev.payorch.worker.sweeper.PaymentSweeper;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** One trace per payment, also when the request ended long ago and another process finishes it. */
class TracingIT {
  final WorkerTestEnv env = new WorkerTestEnv();
  final FakeTrace request = new FakeTrace();

  UUID created() {
    UUID id = UuidV7Generator.generate();
    env.payments.insertPayment(
        id,
        MERCHANT,
        new PaymentRepository.NewPayment(10_000, "INR", "card", "411111", "t-" + id, Map.of()));
    return id;
  }

  List<String> attemptTraces(UUID payment) {
    return JDBC.queryForList(
        "select coalesce(traceparent, 'none') from payment_attempts where payment_id = ? order by attempt_no",
        String.class,
        payment);
  }

  @Test
  void aFailoverDoneByTheWorkerBelongsToTheMerchantsRequest() {
    UUID id = created();
    env.gateways.alpha.behaviour = c -> new GatewayResult.Unknown("read_timeout");
    request.run(() -> env.driver.drive(id, 10_000));
    assertThat(env.paymentState(id)).isEqualTo("resolving");

    JDBC.update(
        "update payment_attempts set created_at = now() - interval '30 seconds', next_check_at = now()");
    env.gateways.alpha.statusBehaviour = a -> StatusReport.of(StatusAnswer.NOT_FOUND);
    StatusResolverJob job =
        new StatusResolverJob(
            env.jdbc,
            env.tx,
            env.payments,
            env.applier,
            env.driver,
            env.gateways.clients(),
            ResolverConfig.defaults(),
            new Random());
    TraceSpan.unrecorded(job::runOnce); // as the scheduler runs it
    assertThat(env.paymentState(id)).isEqualTo("captured");
    assertThat(attemptTraces(id))
        .hasSize(2)
        .allSatisfy(t -> assertThat(t).contains(request.traceId).endsWith("-01"));
  }

  @Test
  void aPaymentPickedUpByTheSweeperKeepsItsTrace() {
    UUID id = created();
    env.gateways.alpha.behaviour =
        c -> {
          throw new dev.payorch.engine.testing.ScriptedGateway.ProcessCrash();
        };
    request.run(() -> {
      try {
        env.driver.drive(id, 10_000);
      } catch (dev.payorch.engine.testing.ScriptedGateway.ProcessCrash died) {
        // the process is gone
      }
    });
    JDBC.update("update payments set updated_at = now() - interval '1 minute'");
    List<Map<String, String>> sent = new ArrayList<>();
    TraceSpan.unrecorded(() ->
        new PaymentSweeper(JDBC, env.driver, Duration.ofSeconds(15), 20, Duration.ofSeconds(10))
            .runOnce());
    assertThat(env.paymentState(id)).isEqualTo("resolving");
    assertThat(
            JDBC.queryForObject(
                "select traceparent from outbox_events where aggregate_id = ? and event_type = 'payment.resolving'",
                String.class,
                id))
        .contains(request.traceId)
        .endsWith("-01");
  }

  @Test
  void eventsCarryTheTraceToWhoeverConsumesThem() {
    UUID traced = created();
    request.run(() -> env.driver.drive(traced, 10_000));
    UUID untraced = created();
    env.driver.drive(untraced, 10_000);

    List<Map<String, String>> sent = new ArrayList<>();
    Queue queue = new PublishOnly((topic, message) -> sent.add(message));
    new OutboxPublisher(JDBC, env.tx, queue, "t", 50).publishBatch();
    assertThat(sent)
        .filteredOn(m -> m.get("aggregate_id").equals(traced.toString()))
        .isNotEmpty()
        .allSatisfy(m -> assertThat(m.get("traceparent")).contains(request.traceId));
    assertThat(sent)
        .filteredOn(m -> m.get("aggregate_id").equals(untraced.toString()))
        .isNotEmpty()
        .allSatisfy(m -> assertThat(m).doesNotContainKey("traceparent"));
  }
}
