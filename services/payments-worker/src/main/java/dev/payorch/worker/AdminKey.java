package dev.payorch.worker;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** The key operators send in {@code X-Admin-Key}. */
public final class AdminKey {
  private final byte[] expected;

  public AdminKey(String expected) {
    this.expected = expected.getBytes(StandardCharsets.UTF_8);
  }

  /** Takes the same time however much of the key is right, so it cannot be guessed bit by bit. */
  public boolean matches(String sent) {
    return sent != null && MessageDigest.isEqual(expected, sent.getBytes(StandardCharsets.UTF_8));
  }
}
