package dev.payorch.api;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import dev.payorch.api.admin.PaymentExplorer;
import dev.payorch.api.admin.RoutingAdmin;
import dev.payorch.api.auth.AdminKeyFilter;
import dev.payorch.api.auth.ApiKeyFilter;
import dev.payorch.api.idempotency.IdempotencyRepository;
import dev.payorch.api.payment.PaymentService;
import dev.payorch.api.payment.RefundService;
import dev.payorch.api.web.OverloadFilter;
import dev.payorch.api.webhook.WebhookService;
import dev.payorch.engine.EngineMetrics;
import dev.payorch.engine.GatewayClients;
import dev.payorch.engine.JdbcOutcomeApplier;
import dev.payorch.engine.OutcomeApplier;
import dev.payorch.engine.PaymentDriver;
import dev.payorch.engine.PaymentRepository;
import dev.payorch.engine.RealSecrets;
import dev.payorch.engine.RefusalBook;
import dev.payorch.engine.RoutingConfiguration;
import dev.payorch.gateway.SimulatedGatewayClient;
import dev.payorch.routing.BreakerGatewayHealth;
import dev.payorch.routing.Router;
import dev.payorch.routing.RoutingStats;
import dev.payorch.routing.RoutingStrategy;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.IntSupplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration
@Import(RoutingConfiguration.class)
class AppConfig {

  @Bean
  RealSecrets realSecrets(
      @Value("${payorch.require-real-secrets:false}") boolean required,
      @Value("${payorch.admin-key:admin_key_dev}") String adminKey,
      @Value("${spring.datasource.password}") String dbPassword,
      @Value("${payorch.gateways.alpha.webhook-secret:whsec_alpha_dev}") String alpha,
      @Value("${payorch.gateways.beta.webhook-secret:whsec_beta_dev}") String beta,
      @Value("${payorch.gateways.gamma.webhook-secret:whsec_gamma_dev}") String gamma) {
    return new RealSecrets(
        required,
        Map.of(
            "admin key", adminKey,
            "database password", dbPassword,
            "webhook secret of alpha", alpha,
            "webhook secret of beta", beta,
            "webhook secret of gamma", gamma));
  }

  @Bean
  FilterRegistrationBean<ApiKeyFilter> apiKeyFilter(JdbcTemplate jdbc) {
    FilterRegistrationBean<ApiKeyFilter> reg = new FilterRegistrationBean<>(new ApiKeyFilter(jdbc));
    reg.addUrlPatterns("/v1/*");
    return reg;
  }

  /** Before the API-key check, which needs the database itself. */
  @Bean
  FilterRegistrationBean<OverloadFilter> overloadFilter(
      HikariDataSource pool,
      MeterRegistry registry,
      @Value("${payorch.overload.max-waiting-for-db:100}") int limit) {
    IntSupplier waiting =
        () -> {
          HikariPoolMXBean stats = pool.getHikariPoolMXBean(); // null until the first connection
          return stats == null ? 0 : stats.getThreadsAwaitingConnection();
        };
    FilterRegistrationBean<OverloadFilter> reg =
        new FilterRegistrationBean<>(new OverloadFilter(waiting, limit, registry));
    reg.addUrlPatterns("/v1/payments", "/v1/payments/*");
    reg.setOrder(0);
    return reg;
  }

  @Bean
  FilterRegistrationBean<AdminKeyFilter> adminKeyFilter(
      @Value("${payorch.admin-key:admin_key_dev}") String adminKey) {
    FilterRegistrationBean<AdminKeyFilter> reg =
        new FilterRegistrationBean<>(new AdminKeyFilter(adminKey));
    reg.addUrlPatterns("/v1/routing/*", "/v1/gateways/*", "/internal/*");
    return reg;
  }

  @Bean
  RoutingAdmin routingAdmin(
      JdbcTemplate jdbc,
      TransactionTemplate tx,
      RoutingStats stats,
      BreakerGatewayHealth health,
      @Value("${payorch.routing.strategy:success-rate}") String strategy) {
    return new RoutingAdmin(jdbc, tx, stats, health, RoutingStrategy.fromConfig(strategy));
  }

  @Bean
  PaymentExplorer paymentExplorer(JdbcTemplate jdbc, PaymentRepository payments) {
    return new PaymentExplorer(jdbc, payments);
  }

  @Bean
  PaymentRepository paymentRepository(JdbcTemplate jdbc, EngineMetrics metrics) {
    return new PaymentRepository(jdbc, metrics);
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
      EngineMetrics metrics,
      RefusalBook refusals,
      @Value("${payorch.resolution.deadline:60s}") Duration deadline,
      @Value("${payorch.resolution.first-check-delay:1s}") Duration firstCheck) {
    return new JdbcOutcomeApplier(jdbc, tx, metrics, refusals, deadline, firstCheck);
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
  PaymentService paymentService(
      TransactionTemplate tx,
      JdbcTemplate jdbc,
      PaymentRepository payments,
      IdempotencyRepository keys,
      PaymentDriver driver,
      @Value("${payorch.request-budget:10s}") Duration budget) {
    return new PaymentService(tx, jdbc, payments, keys, driver, budget.toMillis());
  }

  @Bean
  RefundService refundService(
      TransactionTemplate tx,
      JdbcTemplate jdbc,
      PaymentRepository payments,
      IdempotencyRepository keys) {
    return new RefundService(tx, jdbc, payments, keys);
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
