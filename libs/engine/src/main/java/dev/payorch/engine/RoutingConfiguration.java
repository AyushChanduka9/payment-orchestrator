package dev.payorch.engine;

import dev.payorch.observability.TraceSpan;
import dev.payorch.routing.AdaptiveRouter;
import dev.payorch.routing.BreakerConfig;
import dev.payorch.routing.BreakerGatewayHealth;
import dev.payorch.routing.CircuitBreaker;
import dev.payorch.routing.Router;
import dev.payorch.routing.RoutingConfig;
import dev.payorch.routing.RoutingStats;
import dev.payorch.routing.RoutingStrategy;
import dev.payorch.routing.StatsWindow;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.Random;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/** The routing beans, imported by both services so the API and the worker route identically. */
@Configuration
public class RoutingConfiguration {

  @Bean
  EngineMetrics engineMetrics(MeterRegistry registry) {
    return new EngineMetrics(registry);
  }

  /** Shared as well: the API hears a "no" first, the worker asks again. */
  @Bean
  RefusalBook refusalBook(
      JdbcTemplate jdbc,
      EngineMetrics metrics,
      @Value("${payorch.failover.wait:off}") String mode,
      @Value("${payorch.failover.fixed-wait:0}") int fixedWait,
      @Value("${payorch.failover.follow-up:60,180,600}") java.util.List<Integer> followUp,
      @Value("${payorch.failover.risk-limit:0.005}") double riskLimit,
      @Value("${payorch.failover.evidence-max-age:5s}") Duration evidenceMaxAge) {
    return new RefusalBook(
        jdbc,
        new FailoverWaitConfig(
            FailoverWaitConfig.Mode.valueOf(mode.toUpperCase(java.util.Locale.ROOT)),
            fixedWait,
            followUp,
            riskLimit,
            evidenceMaxAge),
        metrics);
  }

  @Bean
  RoutingRedis routingRedis(
      @Value("${spring.data.redis.host:localhost}") String host,
      @Value("${spring.data.redis.port:6379}") int port,
      @Value("${payorch.routing.redis-timeout:50ms}") Duration timeout) {
    return new RoutingRedis(host, port, timeout);
  }

  /** Breaker state lives in Redis (shared by every instance) and fails open if Redis is down. */
  @Bean
  BreakerGatewayHealth gatewayHealth(RoutingRedis redis) {
    return new BreakerGatewayHealth(
        new CircuitBreaker(
            new RedisBreakerStore(redis.template()),
            BreakerConfig.defaults(),
            System::currentTimeMillis,
            new Random()));
  }

  @Bean
  GatewayGauges gatewayGauges(BreakerGatewayHealth health, GatewayClients clients) {
    return new GatewayGauges(health, clients.byName().keySet().stream().sorted().toList());
  }

  @Bean
  RoutingStats routingStats(
      RoutingRedis redis,
      @Value("${payorch.routing.window:60s}") Duration window,
      @Value("${payorch.routing.window-attempts:500}") int maxAttempts) {
    RedisRoutingStats stats =
        new RedisRoutingStats(
            redis.template(), new StatsWindow(window.toMillis(), 5_000, maxAttempts));
    TraceSpan.unrecorded(stats::warmUp);
    return stats;
  }

  @Bean
  Router router(
      JdbcTemplate jdbc,
      BreakerGatewayHealth health,
      RoutingStats stats,
      MeterRegistry registry,
      @Value("${payorch.routing.strategy:success-rate}") String strategy,
      @Value("${payorch.routing.tie-margin:0.03}") double tieMargin,
      @Value("${payorch.routing.exploration-share:0.05}") double explorationShare,
      @Value("${payorch.routing.fail-cost-minor:500}") long failCostMinor,
      @Value("${payorch.routing.config-max-age:5s}") Duration configMaxAge) {
    RoutingConfig d = RoutingConfig.defaults(RoutingStrategy.fromConfig(strategy));
    RoutingConfig config =
        new RoutingConfig(
            d.strategy(),
            tieMargin,
            d.priorMean(),
            d.priorWeight(),
            d.minBankSamples(),
            explorationShare,
            failCostMinor);
    return new MeteredRouter(
        new AdaptiveRouter(
            config,
            new JdbcGatewayCatalog(jdbc, configMaxAge.toMillis(), System::currentTimeMillis),
            health,
            stats,
            new Random(),
            read -> Thread.startVirtualThread(TraceSpan.carry(read))),
        registry);
  }
}
