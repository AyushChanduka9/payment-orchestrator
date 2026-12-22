package dev.payorch.api.auth;

import dev.payorch.api.web.ErrorBodies;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Operator routes need the admin key in {@code X-Admin-Key}; a merchant key opens none of them. It
 * is registered for those URL patterns only (see AppConfig), so the container's own path
 * normalisation decides what is an admin route, not a string comparison here.
 */
public class AdminKeyFilter extends OncePerRequestFilter {
  private final byte[] adminKey;

  public AdminKeyFilter(String adminKey) {
    if (adminKey == null || adminKey.isBlank()) {
      throw new IllegalArgumentException("payorch.admin-key must not be empty");
    }
    this.adminKey = adminKey.getBytes(StandardCharsets.UTF_8);
  }

  /** Gateways call .../webhooks without an admin key; those are checked by signature. */
  @Override
  protected boolean shouldNotFilter(HttpServletRequest request) {
    return "POST".equals(request.getMethod())
        && request.getServletPath().startsWith("/v1/gateways/")
        && request.getServletPath().endsWith("/webhooks");
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    String key = request.getHeader("X-Admin-Key");
    if (key != null && MessageDigest.isEqual(adminKey, key.getBytes(StandardCharsets.UTF_8))) {
      chain.doFilter(request, response);
      return;
    }
    response.setStatus(401);
    response.setContentType("application/json");
    response
        .getOutputStream()
        .write(
            ErrorBodies.of("unauthorized", "send the admin key in X-Admin-Key", Map.of())
                .getBytes(StandardCharsets.UTF_8));
  }
}
