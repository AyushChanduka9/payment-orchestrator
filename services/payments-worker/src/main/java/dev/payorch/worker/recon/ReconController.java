package dev.payorch.worker.recon;

import dev.payorch.worker.AdminKey;
import java.time.Duration;
import java.time.LocalDate;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** "Run it now", for operators and tests. Protected by the admin key, not a merchant key. */
@RestController
class ReconController {
  private final ReconJob job;
  private final Duration grace;
  private final AdminKey adminKey;

  ReconController(
      ReconJob job, @Value("${payorch.recon.grace:10m}") Duration grace, AdminKey adminKey) {
    this.job = job;
    this.grace = grace;
    this.adminKey = adminKey;
  }

  @PostMapping("/internal/recon/runs")
  ResponseEntity<?> run(
      @RequestHeader(value = "X-Admin-Key", required = false) String key,
      @RequestParam String gateway,
      @RequestParam LocalDate date,
      @RequestParam(value = "grace_seconds", required = false) Long graceSeconds) {
    if (!adminKey.matches(key)) {
      return error(401, "unauthorized", "send the admin key in X-Admin-Key");
    }
    if (!java.util.Set.of("alpha", "beta", "gamma").contains(gateway)) {
      return error(404, "unknown_gateway", "no such gateway");
    }
    ReconJob.Summary s =
        job.run(gateway, date, graceSeconds == null ? grace : Duration.ofSeconds(graceSeconds));
    return ResponseEntity.ok(
        Map.of(
            "gateway", s.gateway(),
            "date", s.date().toString(),
            "rows", s.rows(),
            "undecided", s.undecided(),
            "exceptions", s.openByType()));
  }

  private static ResponseEntity<?> error(int status, String code, String message) {
    return ResponseEntity.status(status)
        .body(Map.of("error", Map.of("code", code, "message", message)));
  }
}
