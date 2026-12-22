package dev.payorch.api.web;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.function.IntSupplier;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Refuses NEW payments and refunds while too many threads wait for a database connection.
 *
 * <p>Virtual threads make it free to accept a request, so without this an overloaded API accepts
 * everything and every customer waits longer and longer. A quick "try again" is better: nothing was
 * stored and nobody was charged, so a retry with the same key is safe.
 *
 * <p>It stands at the door on purpose. Work that was accepted keeps waiting for its connection: a
 * payment that has been charged must be written down, however long that takes. Webhooks are never
 * refused either, because they finish payments.
 */
public class OverloadFilter extends OncePerRequestFilter {
  private final IntSupplier waitingForDb;
  private final int limit;
  private final Counter shed;

  public OverloadFilter(IntSupplier waitingForDb, int limit, MeterRegistry registry) {
    this.waitingForDb = waitingForDb;
    this.limit = limit;
    this.shed =
        Counter.builder("requests.shed")
            .description("New payments and refunds refused because the database was too busy")
            .register(registry);
  }

  @Override
  protected boolean shouldNotFilter(HttpServletRequest request) {
    return !"POST".equals(request.getMethod());
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    if (waitingForDb.getAsInt() < limit) {
      chain.doFilter(request, response);
      return;
    }
    shed.increment();
    response.setStatus(503);
    response.setHeader("Retry-After", "1");
    response.setContentType("application/json");
    response
        .getOutputStream()
        .write(
            ErrorBodies.of("overloaded", "too busy, nothing was charged; retry shortly", Map.of())
                .getBytes(StandardCharsets.UTF_8));
  }
}
