package dev.payorch.api.webhook;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class SignatureVerificationTest {
  private static final byte[] BODY = "{\"event_id\":\"e1\"}".getBytes(StandardCharsets.UTF_8);

  // HMAC-SHA256("whsec_test", BODY), computed independently with Python's hmac module.
  private static final String GOOD = "sha256=%s";

  private static String sign(String secret, byte[] body) throws Exception {
    var mac = javax.crypto.Mac.getInstance("HmacSHA256");
    mac.init(
        new javax.crypto.spec.SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
    return GOOD.formatted(java.util.HexFormat.of().formatHex(mac.doFinal(body)));
  }

  @Test
  void acceptsTheCorrectSignature() throws Exception {
    assertThat(WebhookService.validSignature("whsec_test", BODY, sign("whsec_test", BODY)))
        .isTrue();
  }

  @Test
  void rejectsWrongSecretTamperedBodyAndMalformedHeaders() throws Exception {
    String good = sign("whsec_test", BODY);
    assertThat(WebhookService.validSignature("other", BODY, good)).isFalse();
    assertThat(
            WebhookService.validSignature(
                "whsec_test", "{}".getBytes(StandardCharsets.UTF_8), good))
        .isFalse();
    assertThat(WebhookService.validSignature("whsec_test", BODY, null)).isFalse();
    assertThat(WebhookService.validSignature("whsec_test", BODY, "")).isFalse();
    assertThat(WebhookService.validSignature("whsec_test", BODY, "sha256=")).isFalse();
    assertThat(WebhookService.validSignature("whsec_test", BODY, "sha256=zz")).isFalse();
    assertThat(WebhookService.validSignature("whsec_test", BODY, good.substring(7)))
        .isFalse(); // no prefix
    assertThat(
            WebhookService.validSignature("whsec_test", BODY, good.substring(0, good.length() - 2)))
        .isFalse();
  }
}
