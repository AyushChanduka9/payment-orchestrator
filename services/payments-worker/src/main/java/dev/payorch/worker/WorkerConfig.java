package dev.payorch.worker;

import dev.payorch.core.PaymentMethod;
import dev.payorch.engine.GatewayClients;
import dev.payorch.engine.JdbcOutcomeApplier;
import dev.payorch.engine.OutcomeApplier;
import dev.payorch.engine.PaymentDriver;
import dev.payorch.engine.PaymentRepository;
import dev.payorch.engine.RedisBreakerStore;
import dev.payorch.gateway.SimulatedGatewayClient;
import dev.payorch.queue.Queue;
import dev.payorch.queue.RedisStreamQueue;
import dev.payorch.routing.BreakerConfig;
import dev.payorch.routing.BreakerGatewayHealth;
import dev.payorch.routing.CircuitBreaker;
import dev.payorch.routing.GatewayProfile;
import dev.payorch.routing.PriorityRouter;
import dev.payorch.worker.outbox.OutboxPublisher;
import dev.payorch.worker.outbox.OutboxScheduler;
import dev.payorch.worker.resolver.ResolverConfig;
import dev.payorch.worker.resolver.StatusResolverJob;
import dev.payorch.worker.reversal.ReversalConfig;
import dev.payorch.worker.reversal.ReversalExecutor;
import dev.payorch.worker.sweeper.PaymentSweeper;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.random.RandomGenerator;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration
@EnableScheduling
class WorkerConfig {

  @Bean
  Queue queue(StringRedisTemplate redis) {
    return new RedisStreamQueue(redis);
  }

  @Bean
  OutboxPublisher outboxPublisher(
      JdbcTemplate jdbc,
      TransactionTemplate tx,
      Queue queue,
      @Value("${payorch.outbox.topic:payorch.events}") String topic,
      @Value("${payorch.outbox.batch-size:50}") int batchSize) {
    return new OutboxPublisher(jdbc, tx, queue, topic, batchSize);
  }

  @Bean
  OutboxScheduler outboxScheduler(OutboxPublisher publisher) {
    return new OutboxScheduler(publisher);
  }

  @Bean
  PaymentRepository paymentRepository(JdbcTemplate jdbc) {
    return new PaymentRepository(jdbc);
  }

  @Bean
  OutcomeApplier outcomeApplier(
      JdbcTemplate jdbc,
      TransactionTemplate tx,
      @Value("${payorch.resolution.deadline:60s}") Duration deadline,
      @Value("${payorch.resolution.first-check-delay:1s}") Duration firstCheck) {
    return new JdbcOutcomeApplier(jdbc, tx, deadline, firstCheck);
  }

  /** Same explicit timeouts as the API: no outbound call can hang forever. */
  @Bean
  GatewayClients gatewayClients(
      @Value("${payorch.gateways.base-url:http://localhost:4000/gateways}") String baseUrl,
      @Value("${payorch.gateways.connect-timeout:1s}") Duration connect,
      @Value("${payorch.gateways.read-timeout:3s}") Duration read) {
    Map<String, dev.payorch.gateway.GatewayClient> clients = new LinkedHashMap<>();
    for (String name : List.of("alpha", "beta", "gamma")) {
      clients.put(name, new SimulatedGatewayClient(name, baseUrl + "/" + name, connect, read));
    }
    return new GatewayClients(clients);
  }

  /** Breaker state lives in Redis (shared by every instance) and fails open if Redis is down. */
  @Bean
  BreakerGatewayHealth gatewayHealth(StringRedisTemplate redis) {
    return new BreakerGatewayHealth(
        new CircuitBreaker(
            new RedisBreakerStore(redis),
            BreakerConfig.defaults(),
            System::currentTimeMillis,
            RandomGenerator.getDefault()));
  }

  @Bean
  PaymentDriver paymentDriver(
      TransactionTemplate tx,
      PaymentRepository payments,
      OutcomeApplier applier,
      GatewayClients gateways,
      BreakerGatewayHealth health) {
    Set<PaymentMethod> all = Set.of(PaymentMethod.values());
    Set<String> inr = Set.of("INR");
    PriorityRouter router =
        new PriorityRouter(
            List.of(
                new GatewayProfile("alpha", all, inr),
                new GatewayProfile("beta", all, inr),
                new GatewayProfile("gamma", all, inr)),
            health);
    return new PaymentDriver(
        tx, payments, applier, router, gateways, health, 3, System::currentTimeMillis);
  }

  @Bean
  StatusResolverJob statusResolverJob(
      JdbcTemplate jdbc,
      TransactionTemplate tx,
      OutcomeApplier applier,
      PaymentDriver driver,
      GatewayClients gateways) {
    return new StatusResolverJob(
        jdbc,
        tx,
        applier,
        driver,
        gateways,
        ResolverConfig.defaults(),
        RandomGenerator.getDefault());
  }

  @Bean
  PaymentSweeper paymentSweeper(
      JdbcTemplate jdbc,
      PaymentDriver driver,
      @Value("${payorch.sweeper.grace:15s}") Duration grace) {
    return new PaymentSweeper(jdbc, driver, grace, 20, Duration.ofSeconds(10));
  }

  @Bean
  ReversalExecutor reversalExecutor(
      JdbcTemplate jdbc, TransactionTemplate tx, GatewayClients gateways) {
    return new ReversalExecutor(
        jdbc, tx, gateways, ReversalConfig.defaults(), RandomGenerator.getDefault());
  }

  @Bean
  JobScheduler jobScheduler(
      StatusResolverJob resolver, PaymentSweeper sweeper, ReversalExecutor reversals) {
    return new JobScheduler(resolver, sweeper, reversals);
  }
}
