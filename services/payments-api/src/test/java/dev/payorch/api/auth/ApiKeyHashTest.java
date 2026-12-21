package dev.payorch.api.auth;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ApiKeyHashTest {
  @Test
  void isTheLowercaseHexSha256_matchingTheDevSeed() {
    // The same value db/seed/R__dev_seed.sql stores for the published dev key.
    assertThat(ApiKeyFilter.sha256("test_key_dev_merchant_1"))
        .isEqualTo("e2ed867c7f938f993b624f5af1a9719a2043c3452b67ec1f1cdad0fd4928ad71");
    assertThat(ApiKeyFilter.sha256(""))
        .isEqualTo("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
  }
}
