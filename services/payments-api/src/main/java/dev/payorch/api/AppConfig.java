package dev.payorch.api;

import dev.payorch.api.auth.ApiKeyFilter;
import dev.payorch.api.gateway.GatewayClients;
import dev.payorch.api.idempotency.IdempotencyRepository;
import dev.payorch.api.payment.JdbcOutcomeApplier;
import dev.payorch.api.payment.OutcomeApplier;
import dev.payorch.api.payment.PaymentRepository;
import dev.payorch.api.payment.PaymentService;
import dev.payorch.api.webhook.WebhookService;
import dev.payorch.core.PaymentMethod;
import dev.payorch.gateway.SimulatedGatewayClient;
import dev.payorch.routing.Router;
import dev.payorch.routing.SingleGatewayRouter;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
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
  OutcomeApplier outcomeApplier(JdbcTemplate jdbc, TransactionTemplate tx) {
    return new JdbcOutcomeApplier(jdbc, tx);
  }

  @Bean
  Router router() {
    return new SingleGatewayRouter(
        "alpha", Set.of(PaymentMethod.values()), Set.of("INR")); // Phase 5 adds more gateways
  }

  /** Every outbound call has explicit connect and read timeouts. */
  @Bean
  GatewayClients gatewayClients(
      @Value("${payorch.gateways.alpha.base-url:http://localhost:4000/gateways/alpha}")
          String alphaUrl,
      @Value("${payorch.gateways.connect-timeout:1s}") Duration connect,
      @Value("${payorch.gateways.read-timeout:3s}") Duration read) {
    return new GatewayClients(
        Map.of("alpha", new SimulatedGatewayClient("alpha", alphaUrl, connect, read)));
  }

  @Bean
  PaymentService paymentService(
      TransactionTemplate tx,
      JdbcTemplate jdbc,
      PaymentRepository payments,
      IdempotencyRepository keys,
      OutcomeApplier applier,
      Router router,
      GatewayClients gateways) {
    return new PaymentService(tx, jdbc, payments, keys, applier, router, gateways);
  }

  /** Shared secrets per gateway. The defaults are the simulator's published dev secrets. */
  @Bean
  WebhookService webhookService(
      @Value("${payorch.gateways.alpha.webhook-secret:whsec_alpha_dev}") String alphaSecret,
      JdbcTemplate jdbc,
      TransactionTemplate tx,
      OutcomeApplier applier,
      PaymentService payments) {
    return new WebhookService(Map.of("alpha", alphaSecret), jdbc, tx, applier, payments);
  }
}
