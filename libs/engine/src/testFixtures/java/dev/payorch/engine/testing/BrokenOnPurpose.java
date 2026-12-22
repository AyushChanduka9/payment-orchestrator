package dev.payorch.engine.testing;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * This test puts rows into the database that the engine itself would never leave behind, so the
 * invariants are not checked after it. Its rows are deleted instead, to not blame the next test.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.TYPE, ElementType.METHOD})
public @interface BrokenOnPurpose {
  /** Why. */
  String value();
}
