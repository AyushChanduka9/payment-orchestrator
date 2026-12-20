package dev.payorch.routing;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** Enforces the "domain code is plain Java" rule from the spec's code conventions. */
class PlainJavaTest {

  @Test
  void springIsNotOnTheClasspath() {
    assertThatThrownBy(() -> Class.forName("org.springframework.context.ApplicationContext"))
        .isInstanceOf(ClassNotFoundException.class);
  }

  @Test
  void jdbcDriverIsNotOnTheClasspath() {
    assertThatThrownBy(() -> Class.forName("org.postgresql.Driver"))
        .isInstanceOf(ClassNotFoundException.class);
  }
}
