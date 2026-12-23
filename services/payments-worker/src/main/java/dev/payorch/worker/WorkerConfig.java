package dev.payorch.worker;

import dev.payorch.engine.EngineMetrics;
import dev.payorch.engine.GatewayClients;
import dev.payorch.engine.InvariantChecker;
import dev.payorch.engine.JdbcOutcomeApplier;
import dev.payorch.engine.OutcomeApplier;
import dev.payorch.engine.PaymentDriver;
import dev.payorch.engine.PaymentRepository;
import dev.payorch.engine.RealSecrets;
import dev.payorch.engine.RefusalBook;
import dev.payorch.engine.RoutingConfiguration;
import dev.payorch.gateway.SimulatedGatewayClient;
import dev.payorch.queue.Queue;
import dev.payorch.queue.RedisStreamQueue;
import dev.payorch.queue.SqsQueue;
import dev.payorch.routing.BreakerGatewayHealth;
import dev.payorch.routing.Router;
import dev.payorch.routing.RoutingStats;
import dev.payorch.worker.invariants.InvariantJob;
import dev.payorch.worker.merchant.MerchantWebhookConsumer;
import dev.payorch.worker.merchant.MerchantWebhookSender;
import dev.payorch.worker.outbox.OutboxPublisher;
import dev.payorch.worker.outbox.OutboxScheduler;
import dev.payorch.worker.recon.ReconJob;
import dev.payorch.worker.recon.ReconScheduler;
import dev.payorch.worker.resolver.RefusalFollowUpJob;
import dev.payorch.worker.resolver.ResolverConfig;
import dev.payorch.worker.resolver.StatusResolverJob;
import dev.payorch.worker.reversal.RefundExecutor;
import dev.payorch.worker.reversal.ReversalConfig;
import dev.payorch.worker.reversal.ReversalExecutor;
import dev.payorch.worker.sweeper.PaymentSweeper;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.support.TransactionTemplate;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.services.sqs.SqsClient;

@Configuration
@EnableScheduling
@Import(RoutingConfiguration.class)
class WorkerConfig {

  private static final String TOPIC = "payorch.events";

  @Bean
  @ConditionalOnProperty(name = "payorch.queue.type", havingValue = "redis", matchIfMissing = true)
  Queue redisQueue(StringRedisTemplate redis) {
    return new RedisStreamQueue(redis);
  }

  /** Region and credentials come from the environment: in ECS, from the task's own role. */
  @Bean
  @ConditionalOnProperty(name = "payorch.queue.type", havingValue = "sqs")
  Queue sqsQueue(@Value("${payorch.queue.sqs-url}") String url) {
    return new SqsQueue(
        SqsClient.builder().httpClient(UrlConnectionHttpClient.create()).build(),
        Map.of(TOPIC, url));
  }

  @Bean
  RealSecrets realSecrets(
      @Value("${payorch.require-real-secrets:false}") boolean required,
      @Value("${payorch.admin-key:admin_key_dev}") String adminKey,
      @Value("${spring.datasource.password}") String dbPassword) {
    return new RealSecrets(
        required, Map.of("admin key", adminKey, "database password", dbPassword));
  }

  @Bean
  MerchantWebhookConsumer merchantWebhookConsumer(JdbcTemplate jdbc, Queue queue) {
    return new MerchantWebhookConsumer(jdbc, queue, TOPIC);
  }

  /** 15 tries, with pauses that grow from seconds to an hour: a few hours in total. */
  @Bean
  MerchantWebhookSender merchantWebhookSender(
      JdbcTemplate jdbc,
      @Value("${payorch.merchant-webhooks.allow-http:false}") boolean allowHttp,
      @Value("${payorch.merchant-webhooks.timeout:5s}") Duration timeout) {
    return new MerchantWebhookSender(jdbc, allowHttp, timeout, Duration.ofSeconds(60), 15, 20);
  }

  @Bean
  OutboxPublisher outboxPublisher(
      JdbcTemplate jdbc,
      TransactionTemplate tx,
      Queue queue,
      @Value("${payorch.outbox.batch-size:50}") int batchSize) {
    return new OutboxPublisher(jdbc, tx, queue, TOPIC, batchSize);
  }

  @Bean
  OutboxScheduler outboxScheduler(OutboxPublisher publisher) {
    return new OutboxScheduler(publisher);
  }

  @Bean
  PaymentRepository paymentRepository(JdbcTemplate jdbc, EngineMetrics metrics) {
    return new PaymentRepository(jdbc, metrics);
  }

  @Bean
  OutcomeApplier outcomeApplier(
      JdbcTemplate jdbc,
      TransactionTemplate tx,
      EngineMetrics metrics,
      RefusalBook refusals,
      @Value("${payorch.resolution.deadline:60s}") Duration deadline,
      @Value("${payorch.resolution.first-check-delay:1s}") Duration firstCheck) {
    return new JdbcOutcomeApplier(jdbc, tx, metrics, refusals, deadline, firstCheck);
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

  @Bean
  PaymentDriver paymentDriver(
      TransactionTemplate tx,
      PaymentRepository payments,
      OutcomeApplier applier,
      Router router,
      GatewayClients gateways,
      BreakerGatewayHealth health,
      RoutingStats stats,
      EngineMetrics metrics) {
    return new PaymentDriver(
        tx,
        payments,
        applier,
        router,
        gateways,
        health,
        stats,
        metrics,
        3,
        System::currentTimeMillis);
  }

  @Bean
  StatusResolverJob statusResolverJob(
      JdbcTemplate jdbc,
      TransactionTemplate tx,
      PaymentRepository payments,
      OutcomeApplier applier,
      PaymentDriver driver,
      GatewayClients gateways) {
    return new StatusResolverJob(
        jdbc,
        tx,
        payments,
        applier,
        driver,
        gateways,
        ResolverConfig.defaults(),
        new java.util.Random());
  }

  @Bean
  RefusalFollowUpJob refusalFollowUpJob(
      JdbcTemplate jdbc,
      TransactionTemplate tx,
      OutcomeApplier applier,
      GatewayClients gateways,
      RefusalBook refusals) {
    return new RefusalFollowUpJob(jdbc, tx, applier, gateways, refusals, 50);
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
        jdbc, tx, gateways, ReversalConfig.defaults(), new java.util.Random());
  }

  @Bean
  RefundExecutor refundExecutor(
      JdbcTemplate jdbc, TransactionTemplate tx, GatewayClients gateways) {
    return new RefundExecutor(
        jdbc, tx, gateways, ReversalConfig.defaults(), new java.util.Random());
  }

  @Bean
  ReconJob reconJob(
      JdbcTemplate jdbc,
      TransactionTemplate tx,
      GatewayClients gateways,
      @Value("${payorch.recon.grace:10m}") Duration grace,
      @Value("${payorch.recon.lookback-days:3}") int lookbackDays) {
    return new ReconJob(jdbc, tx, gateways, grace, lookbackDays);
  }

  @Bean
  AdminKey adminKey(@Value("${payorch.admin-key:admin_key_dev}") String key) {
    return new AdminKey(key);
  }

  @Bean
  InvariantJob invariantJob(JdbcTemplate jdbc, MeterRegistry registry) {
    return new InvariantJob(new InvariantChecker(jdbc), registry);
  }

  /** Off in local compose: the simulator forgets past days when it restarts. */
  @Bean
  @ConditionalOnProperty(name = "payorch.recon.daily", matchIfMissing = true)
  ReconScheduler reconScheduler(ReconJob job) {
    return new ReconScheduler(job);
  }

  @Bean
  JobScheduler jobScheduler(
      StatusResolverJob resolver,
      RefusalFollowUpJob followUp,
      RefusalBook refusals,
      PaymentSweeper sweeper,
      ReversalExecutor reversals,
      RefundExecutor refunds,
      MerchantWebhookConsumer events,
      MerchantWebhookSender webhooks) {
    return new JobScheduler(
        resolver, followUp, refusals, sweeper, reversals, refunds, events, webhooks);
  }
}
