package dev.payorch.engine;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.junit.jupiter.api.Test;

class RealSecretsTest {
  private static final String GOOD = "k".repeat(40);

  @Test
  void aServiceThatMustHaveRealSecretsRefusesThePublishedOnes_withoutPrintingThem() {
    for (String dev : new String[] {"admin_key_dev", "whsec_alpha_dev", "payorch_app"}) {
      assertThatThrownBy(() -> new RealSecrets(true, Map.of("admin key", dev, "other", GOOD)))
          .hasMessageContaining("admin key")
          .hasMessageNotContaining("other")
          .hasMessageNotContaining(dev);
    }
    assertThatThrownBy(() -> new RealSecrets(true, Map.of("admin key", "")))
        .hasMessageContaining("admin key");
  }

  @Test
  void realOnesAreFine_andLocallyAnythingGoes() {
    assertThatCode(() -> new RealSecrets(true, Map.of("admin key", GOOD)))
        .doesNotThrowAnyException();
    assertThatCode(() -> new RealSecrets(false, Map.of("admin key", "admin_key_dev")))
        .doesNotThrowAnyException();
  }
}
