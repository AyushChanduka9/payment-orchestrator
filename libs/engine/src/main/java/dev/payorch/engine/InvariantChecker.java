package dev.payorch.engine;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Runs the checks in {@code db/checks} against the database. They only read. The files are packed
 * into the jar, so the worker, the tests and a person with psql all run exactly the same SQL.
 *
 * <p>This sees only what the engine wrote down. Whether that matches what the gateways really did
 * is checked against the simulator by {@code scripts/check-invariants.py}.
 */
public class InvariantChecker {
  private static final List<String> CHECKS =
      List.of(read("checks/invariants.sql"), read("checks/ledger.sql"));

  /**
   * @param detail the id of the offending row, or the two figures that disagree
   */
  public record Violation(String name, String detail) {}

  private final JdbcTemplate jdbc;

  public InvariantChecker(JdbcTemplate jdbc) {
    this.jdbc = new JdbcTemplate(jdbc.getDataSource());
    this.jdbc.setQueryTimeout(30); // a full scan must never hold on to the database forever
  }

  /** Everything that is wrong right now; empty means correct. */
  public List<Violation> check() {
    return CHECKS.stream()
        .flatMap(sql ->
            jdbc
                .query(
                    sql,
                    (rs, i) -> new Violation(rs.getString("violation"), rs.getString("detail")))
                .stream())
        .toList();
  }

  private static String read(String path) {
    try (InputStream in = InvariantChecker.class.getClassLoader().getResourceAsStream(path)) {
      if (in == null) throw new IllegalStateException(path + " is missing from the classpath");
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
