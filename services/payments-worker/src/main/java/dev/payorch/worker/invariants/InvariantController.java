package dev.payorch.worker.invariants;

import dev.payorch.engine.InvariantChecker.Violation;
import dev.payorch.worker.AdminKey;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/** "Is everything right, now?", for scripts and operators. */
@RestController
class InvariantController {
  private static final int LISTED = 100;
  private final InvariantJob job;
  private final AdminKey adminKey;

  InvariantController(InvariantJob job, AdminKey adminKey) {
    this.job = job;
    this.adminKey = adminKey;
  }

  @GetMapping("/internal/invariants")
  ResponseEntity<?> check(@RequestHeader(value = "X-Admin-Key", required = false) String key) {
    if (!adminKey.matches(key)) {
      return ResponseEntity.status(401)
          .body(
              Map.of(
                  "error",
                  Map.of("code", "unauthorized", "message", "send the admin key in X-Admin-Key")));
    }
    List<Violation> found = job.runOnce();
    return ResponseEntity.ok(
        Map.of("count", found.size(), "violations", found.stream().limit(LISTED).toList()));
  }
}
