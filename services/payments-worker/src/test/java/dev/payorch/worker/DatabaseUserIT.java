package dev.payorch.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.payorch.engine.testing.PostgresTestBase;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** The services' database user: enough for their work, and no way around the ledger's guards. */
class DatabaseUserIT {
  static final JdbcTemplate APP =
      new JdbcTemplate(
          new DriverManagerDataSource(
              PostgresTestBase.POSTGRES.getJdbcUrl(), "payorch_app", "payorch_app"));

  @ParameterizedTest
  @ValueSource(
      strings = {
        "UPDATE ledger_entries SET amount_minor = 1",
        "DELETE FROM ledger_entries",
        "DELETE FROM ledger_journals",
        "TRUNCATE ledger_entries",
        "ALTER TABLE ledger_entries DISABLE TRIGGER USER",
        "SET session_replication_role = replica", // switches every trigger off
        "ALTER TABLE payments DROP CONSTRAINT refunds_never_exceed_capture",
        "DROP INDEX one_active_attempt_per_payment",
        "DELETE FROM payments",
        "UPDATE merchants SET webhook_url = 'https://evil.example'",
        "CREATE TABLE mine (x int)",
      })
  void isRefused(String sql) {
    assertThatThrownBy(() -> APP.execute(sql))
        .hasStackTraceContaining("ERROR")
        .satisfies(e ->
            assertThat(org.assertj.core.util.Throwables.getStackTrace(e))
                .containsAnyOf("permission denied", "must be owner"));
  }

  /** A table that a migration forgot to open would only fail when its feature is used. */
  @Test
  void everyTableTheServicesUseIsOpenToThem() {
    List<String> closed =
        PostgresTestBase.JDBC.queryForList(
            "SELECT relname FROM pg_class WHERE relkind = 'r' AND relnamespace = 'public'::regnamespace"
                + " AND NOT has_table_privilege('payorch_app', oid, 'SELECT')",
            String.class);
    assertThat(closed).containsExactlyInAnyOrder("flyway_schema_history", "app_meta");
  }
}
