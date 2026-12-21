package dev.payorch.api;

import dev.payorch.api.auth.ApiKeyFilter;
import dev.payorch.api.idempotency.IdempotencyRepository;
import dev.payorch.api.payment.PaymentService;
import dev.payorch.api.webhook.WebhookService;
import dev.payorch.core.PaymentMethod;
import dev.payorch.engine.GatewayClients;
import dev.payorch.engine.JdbcOutcomeApplier;
import dev.payorch.engine.OutcomeApplier;
import dev.payorch.engine.PaymentDriver;
import dev.payorch.engine.PaymentRepository;
import dev.payorch.engine.RedisBreakerStore;
import dev.payorch.gateway.SimulatedGatewayClient;
import dev.payorch.routing.BreakerConfig;
import dev.payorch.routing.BreakerGatewayHealth;
import dev.payorch.routing.CircuitBreaker;
import dev.payorch.routing.GatewayProfile;
import dev.payorch.routing.PriorityRouter;
import dev.payorch.routing.Router;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.random.RandomGenerator;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration
class AppConfig {

  @Bean
  FilterRegistrationBean<ApiKeyFilter> apiKeyFilter(JdbcTemplate jdbc) {
    FilterRegistrationBean<ApiKeyFilter> reg = new FilterRegistrationBean<>(new ApiKeyFilter(jdbc));
    reg.addUrlPatterns("/v1/*");
    return reg;
  }

  @Bean
  PaymentRepository paymentRepository(JdbcTemplate jdbc) {
    return new PaymentRepository(jdbc);
  }

  @Bean
  IdempotencyRepository idempotencyRepository(
      JdbcTemplate jdbc, @Value("${payorch.idempotency.lease:30s}") Duration lease) {
    return new IdempotencyRepository(jdbc, lease);
  }

  @Bean
  OutcomeApplier outcomeApplier(
      JdbcTemplate jdbc,
      TransactionTemplate tx,
      @Value("${payorch.resolution.deadline:60s}") Duration deadline,
      @Value("${payorch.resolution.first-check-delay:1s}") Duration firstCheck) {
    return new JdbcOutcomeApplier(jdbc, tx, deadline, firstCheck);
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
  Router router(BreakerGatewayHealth health) {
    Set<PaymentMethod> all = Set.of(PaymentMethod.values());
    Set<String> inr = Set.of("INR");
    return new PriorityRouter(
        List.of(
            new GatewayProfile("alpha", all, inr),
            new GatewayProfile("beta", all, inr),
            new GatewayProfile("gamma", all, inr)),
        health);
  }

  /** Every outbound call has explicit connect and read timeouts. */
  @Bean
  GatewayClients gatewayClients(
      @Value("${payorch.gateways.base-url:http://localhost:4000/gateways}") String baseUrl,
      @Value("${payorch.gateways.connect-timeout:1s}") Duration connect,
      @Value("${payorch.gateways.read-timeout:3s}") Duration read) {
    Map<String, dev.payorch.gateway.GatewayClient> clients = new java.util.LinkedHashMap<>();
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
      BreakerGatewayHealth health) {
    return new PaymentDriver(
        tx, payments, applier, router, gateways, health, 3, System::currentTimeMillis);
  }

  @Bean
  PaymentService paymentService(
      TransactionTemplate tx,
      JdbcTemplate jdbc,
      PaymentRepository payments,
      IdempotencyRepository keys,
      PaymentDriver driver,
      @Value("${payorch.request-budget:10s}") Duration budget) {
    return new PaymentService(tx, jdbc, payments, keys, driver, budget.toMillis());
  }

  /** Shared secrets per gateway. The defaults are the simulator's published dev secrets. */
  @Bean
  WebhookService webhookService(
      @Value("${payorch.gateways.alpha.webhook-secret:whsec_alpha_dev}") String alpha,
      @Value("${payorch.gateways.beta.webhook-secret:whsec_beta_dev}") String beta,
      @Value("${payorch.gateways.gamma.webhook-secret:whsec_gamma_dev}") String gamma,
      JdbcTemplate jdbc,
      TransactionTemplate tx,
      OutcomeApplier applier,
      PaymentDriver driver,
      @Value("${payorch.request-budget:10s}") Duration budget) {
    return new WebhookService(
        Map.of("alpha", alpha, "beta", beta, "gamma", gamma),
        jdbc,
        tx,
        applier,
        driver,
        budget.toMillis());
  }
}
