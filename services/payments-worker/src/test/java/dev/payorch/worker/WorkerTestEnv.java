package dev.payorch.worker;

import static dev.payorch.engine.testing.PostgresTestBase.DATA_SOURCE;
import static dev.payorch.engine.testing.PostgresTestBase.JDBC;

import dev.payorch.core.PaymentMethod;
import dev.payorch.engine.EngineMetrics;
import dev.payorch.engine.FailoverWaitConfig;
import dev.payorch.engine.GatewayClients;
import dev.payorch.engine.JdbcOutcomeApplier;
import dev.payorch.engine.OutcomeApplier;
import dev.payorch.engine.PaymentDriver;
import dev.payorch.engine.PaymentRepository;
import dev.payorch.engine.RefusalBook;
import dev.payorch.engine.testing.Gateways;
import dev.payorch.engine.testing.PostgresTestBase;
import dev.payorch.gateway.GatewayClient;
import dev.payorch.routing.GatewayAvailability;
import dev.payorch.routing.GatewayHealth;
import dev.payorch.routing.GatewayProfile;
import dev.payorch.routing.PriorityRouter;
import dev.payorch.routing.RoutingStats;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Wires the engine pieces the worker jobs need, against the shared test Postgres. */
final class WorkerTestEnv {
  final JdbcTemplate jdbc = JDBC;
  final TransactionTemplate tx =
      new TransactionTemplate(new DataSourceTransactionManager(DATA_SOURCE));
  final Gateways gateways = new Gateways();
  final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  final EngineMetrics metrics = new EngineMetrics(meters);
  final RefusalBook refusals;
  final OutcomeApplier applier;
  final PaymentRepository payments = new PaymentRepository(jdbc, metrics);
  final GatewayClients clients;
  final PaymentDriver driver;

  WorkerTestEnv() {
    this(null);
  }

  /**
   * @param custom gateways to use instead of the scripted ones
   */
  WorkerTestEnv(Map<String, GatewayClient> custom) {
    this(custom, FailoverWaitConfig.of(FailoverWaitConfig.Mode.OFF, 0));
  }

  WorkerTestEnv(Map<String, GatewayClient> custom, FailoverWaitConfig waits) {
    refusals = new RefusalBook(jdbc, waits, metrics);
    applier =
        new JdbcOutcomeApplier(
            jdbc, tx, metrics, refusals, Duration.ofSeconds(60), Duration.ofSeconds(1));
    clients = custom == null ? gateways.clients() : new GatewayClients(custom);
    // Each test starts clean: leftover due checks from other tests would be picked up by the jobs.
    PostgresTestBase.deletePayments();
    Set<PaymentMethod> all = Set.of(PaymentMethod.values());
    PriorityRouter router =
        new PriorityRouter(
            List.of(
                new GatewayProfile("alpha", all, Set.of("INR")),
                new GatewayProfile("beta", all, Set.of("INR")),
                new GatewayProfile("gamma", all, Set.of("INR"))),
            GatewayAvailability.ALWAYS);
    driver =
        new PaymentDriver(
            tx,
            payments,
            applier,
            router,
            clients,
            GatewayHealth.NONE,
            RoutingStats.NONE,
            metrics,
            3,
            System::currentTimeMillis);
  }

  /** Moves everything in the database into the past, which is the same as waiting. */
  void pass(double seconds) {
    String s = " - make_interval(secs => " + seconds + ")";
    jdbc.update(
        "UPDATE payments SET updated_at = updated_at"
            + s
            + ", resolve_deadline = resolve_deadline"
            + s);
    jdbc.update(
        "UPDATE payment_attempts SET created_at = created_at"
            + s
            + ", next_check_at = next_check_at"
            + s);
    jdbc.update("UPDATE reversals SET next_try_at = next_try_at" + s);
    jdbc.update("UPDATE refunds SET next_try_at = next_try_at" + s);
    jdbc.update(
        "UPDATE gateway_refusals SET said_no_at = said_no_at"
            + s
            + ", believed_at = believed_at"
            + s
            + ", next_check_at = next_check_at"
            + s);
  }

  String paymentState(UUID p) {
    return jdbc.queryForObject("select state from payments where id = ?", String.class, p);
  }

  String attemptState(UUID a) {
    return jdbc.queryForObject("select state from payment_attempts where id = ?", String.class, a);
  }

  int outbox(UUID p, String type) {
    return jdbc.queryForObject(
        "select count(*) from outbox_events where aggregate_id = ? and event_type = ?",
        Integer.class,
        p,
        type);
  }
}
