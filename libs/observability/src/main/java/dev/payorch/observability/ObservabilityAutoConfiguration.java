package dev.payorch.observability;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.autoconfigure.metrics.MeterRegistryCustomizer;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.annotation.Bean;

/** Tags every metric with the service name so API and worker series can be told apart. */
@AutoConfiguration
public class ObservabilityAutoConfiguration {

  @Bean
  MeterRegistryCustomizer<MeterRegistry> commonServiceTag(
      @Value("${spring.application.name:unknown}") String service) {
    return registry -> registry.config().commonTags("service", service);
  }
}
