package dev.payorch.worker;

import static dev.payorch.engine.testing.PostgresTestBase.DATA_SOURCE;
import static dev.payorch.engine.testing.PostgresTestBase.JDBC;

import dev.payorch.core.PaymentMethod;
import dev.payorch.engine.EngineMetrics;
import dev.payorch.engine.JdbcOutcomeApplier;
import dev.payorch.engine.OutcomeApplier;
import dev.payorch.engine.PaymentDriver;
import dev.payorch.engine.PaymentRepository;
import dev.payorch.engine.testing.Gateways;
import dev.payorch.routing.GatewayAvailability;
import dev.payorch.routing.GatewayHealth;
import dev.payorch.routing.GatewayProfile;
import dev.payorch.routing.PriorityRouter;
import dev.payorch.routing.RoutingStats;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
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
  final OutcomeApplier applier = new JdbcOutcomeApplier(jdbc, tx, metrics);
  final PaymentRepository payments = new PaymentRepository(jdbc, metrics);
  final PaymentDriver driver;

  WorkerTestEnv() {
    // Each test starts clean: leftover due checks from other tests would be picked up by the jobs.
    jdbc.execute(
        // The ledger refuses TRUNCATE, so a superuser test connection switches triggers off for
        // this.
        "SET session_replication_role = replica; TRUNCATE payments, payment_attempts, reversals, idempotency_keys, inbound_webhook_events,"
            + " outbox_events CASCADE");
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
            gateways.clients(),
            GatewayHealth.NONE,
            RoutingStats.NONE,
            metrics,
            3,
            System::currentTimeMillis);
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
