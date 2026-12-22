package dev.payorch.engine;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import io.lettuce.core.resource.ClientResources;
import io.lettuce.core.resource.Delay;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * Routing's own Redis connection. The default one waits up to 2 s, which is fine for a queue but
 * not while a customer waits. This one gives up quickly, fails at once while disconnected, and
 * keeps trying to reconnect. It wraps the template instead of being one, so Spring Boot still
 * creates its default Redis beans.
 */
public final class RoutingRedis implements DisposableBean {
  private static final Logger log = LoggerFactory.getLogger(RoutingRedis.class);

  private final ClientResources resources;
  private final LettuceConnectionFactory factory;
  private final StringRedisTemplate template;

  public RoutingRedis(String host, int port, Duration commandTimeout) {
    resources =
        ClientResources.builder().reconnectDelay(Delay.constant(Duration.ofMillis(500))).build();
    factory =
        new LettuceConnectionFactory(
            new RedisStandaloneConfiguration(host, port),
            LettuceClientConfiguration.builder()
                .clientResources(resources)
                .commandTimeout(commandTimeout)
                .clientOptions(
                    ClientOptions.builder()
                        .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
                        .socketOptions(
                            SocketOptions.builder().connectTimeout(Duration.ofSeconds(1)).build())
                        .build())
                .build());
    factory.afterPropertiesSet();
    factory.start();
    template = new StringRedisTemplate(factory);
    try {
      template.hasKey("warm-up"); // connect now, not during the first payment
    } catch (RuntimeException e) {
      log.warn("routing Redis is not reachable yet; using static priority until it is");
    }
  }

  public StringRedisTemplate template() {
    return template;
  }

  @Override
  public void destroy() {
    factory.destroy();
    resources.shutdown();
  }
}
