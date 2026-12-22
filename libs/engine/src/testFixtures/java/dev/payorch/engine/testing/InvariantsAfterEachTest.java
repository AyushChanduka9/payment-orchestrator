package dev.payorch.engine.testing;

import dev.payorch.engine.InvariantChecker;
import dev.payorch.engine.InvariantChecker.Violation;
import java.util.List;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.platform.commons.support.AnnotationSupport;

/**
 * Checks the invariants after every integration test that uses {@link PostgresTestBase}, without
 * the test asking for it (registered through META-INF/services). A new test is covered by default
 * and has to say why if it should not be: {@link BrokenOnPurpose}.
 */
public class InvariantsAfterEachTest implements AfterEachCallback {
  /** Kept here: asking PostgresTestBase would load that class and start a database. */
  static volatile boolean databaseUsed;

  @Override
  public void afterEach(ExtensionContext test) {
    if (!databaseUsed || test.getExecutionException().isPresent()) return;
    boolean broken =
        AnnotationSupport.isAnnotated(test.getElement(), BrokenOnPurpose.class)
            || AnnotationSupport.isAnnotated(test.getTestClass(), BrokenOnPurpose.class);
    if (broken) {
      PostgresTestBase.deletePayments();
      return;
    }
    List<Violation> found = new InvariantChecker(PostgresTestBase.JDBC).check();
    if (!found.isEmpty()) {
      PostgresTestBase.deletePayments();
      throw new AssertionError("the test left broken invariants behind: " + found);
    }
  }
}
