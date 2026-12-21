package dev.payorch.api.webhook;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class WebhookController {
  private final WebhookService service;

  public WebhookController(WebhookService service) {
    this.service = service;
  }

  /** The body is taken as raw bytes: the signature covers exactly what was sent. */
  @PostMapping("/v1/gateways/{gateway}/webhooks")
  ResponseEntity<String> receive(
      @PathVariable String gateway,
      @RequestHeader(value = "X-Signature", required = false) String signature,
      @RequestBody(required = false) byte[] raw) {
    String result = service.handle(gateway, raw == null ? new byte[0] : raw, signature);
    return ResponseEntity.ok()
        .contentType(MediaType.APPLICATION_JSON)
        .body("{\"result\":\"" + result + "\"}");
  }
}
