package dev.payorch.routing;

import dev.payorch.core.PaymentMethod;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;

/**
 * The bank or card network behind an instrument: the finest level at which success rates are kept.
 *
 * <p>Only known banks get their own bucket. The instrument comes from the merchant, so using it
 * unchecked would let anyone create unlimited Redis keys.
 */
public final class BankBuckets {
  public static final String OTHER = "other";
  private static final Set<String> BANKS = Set.of("ARKB", "BRLN", "CRST", "DLTA", "EMRD");

  private BankBuckets() {}

  /** Every bucket a method can have. */
  public static List<String> all(PaymentMethod method) {
    return method == PaymentMethod.CARD
        ? List.of("nimbus", "vertex")
        : Stream.concat(BANKS.stream().sorted(), Stream.of(OTHER)).toList();
  }

  public static String of(PaymentMethod method, String instrument) {
    if (instrument == null || instrument.isEmpty()) return OTHER;
    if (method == PaymentMethod.CARD) {
      char first = instrument.charAt(0);
      return first == '5' || first == '6' ? "vertex" : "nimbus";
    }
    String bank =
        method == PaymentMethod.UPI
            ? instrument.substring(instrument.lastIndexOf('@') + 1)
            : instrument;
    bank = bank.toUpperCase(Locale.ROOT);
    return BANKS.contains(bank) ? bank : OTHER;
  }
}
