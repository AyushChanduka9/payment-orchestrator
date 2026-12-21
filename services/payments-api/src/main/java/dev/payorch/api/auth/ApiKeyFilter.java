package dev.payorch.api.auth;

import dev.payorch.api.web.ErrorBodies;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * API-key auth for /v1/**: "Authorization: Bearer <key>". Only the SHA-256 of a key is stored, so a
 * leaked database does not leak working keys. (Keys are long random strings, so a plain hash is
 * enough; passwords would need a slow hash.) No Spring Security: one filter is all we need.
 */
public class ApiKeyFilter extends OncePerRequestFilter {
  public static final String MERCHANT_ATTRIBUTE = "payorch.merchantId";

  private final JdbcTemplate jdbc;

  public ApiKeyFilter(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  protected boolean shouldNotFilter(HttpServletRequest request) {
    return !request.getRequestURI().startsWith("/v1/payments");
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    String header = request.getHeader("Authorization");
    if (header != null && header.startsWith("Bearer ") && header.length() > 7) {
      List<UUID> found =
          jdbc.queryForList(
              "SELECT id FROM merchants WHERE api_key_hash = ?",
              UUID.class,
              sha256(header.substring(7).trim()));
      if (!found.isEmpty()) {
        request.setAttribute(MERCHANT_ATTRIBUTE, found.get(0));
        chain.doFilter(request, response);
        return;
      }
    }
    response.setStatus(401);
    response.setContentType("application/json");
    response
        .getOutputStream()
        .write(
            ErrorBodies.of("unauthorized", "missing or invalid API key", Map.of())
                .getBytes(StandardCharsets.UTF_8));
  }

  public static String sha256(String s) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
