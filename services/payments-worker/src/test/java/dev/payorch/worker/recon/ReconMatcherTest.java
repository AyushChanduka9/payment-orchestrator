package dev.payorch.worker.recon;

import static org.assertj.core.api.Assertions.assertThat;

import dev.payorch.gateway.SettlementReport.Row;
import dev.payorch.worker.recon.ReconMatcher.Kind;
import dev.payorch.worker.recon.ReconMatcher.Movement;
import dev.payorch.worker.recon.ReconMatcher.Result;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ReconMatcherTest {
  static final Instant NOON = Instant.parse("2026-01-01T12:00:00Z");
  static final Instant CUTOFF = NOON.plusSeconds(3600);
  final UUID attempt = UUID.randomUUID();
  final UUID refund = UUID.randomUUID();

  Row charge(long amount, long fee, String status, Instant at) {
    return new Row(attempt.toString(), "", "charge", amount, fee, "INR", status, at);
  }

  Row refundRow(long amount) {
    return new Row(
        attempt.toString(), refund.toString(), "refund", amount, 0, "INR", "succeeded", NOON);
  }

  Movement ours(long amount, Long fee, String state, boolean booked) {
    return new Movement(attempt, attempt, true, amount, fee, "INR", state, booked);
  }

  Movement ourRefund(long amount, String state, boolean booked) {
    return new Movement(refund, attempt, false, amount, null, "INR", state, booked);
  }

  static Result match(List<Row> rows, Movement... ours) {
    Map<String, Movement> known = new HashMap<>();
    for (Movement m : ours) known.put(m.subject(), m);
    return ReconMatcher.match(rows, known, List.of(), Set.of(), CUTOFF);
  }

  static void expect(Result r, Kind... kinds) {
    assertThat(r.differences()).extracting(ReconMatcher.Difference::kind).containsExactly(kinds);
  }

  @Test
  void agreementIsSilent() {
    Result r =
        match(
            List.of(charge(10_000, 200, "succeeded", NOON), refundRow(300)),
            ours(10_000, 200L, "succeeded", true),
            ourRefund(300, "succeeded", true));
    expect(r);
    assertThat(r.undecided()).isEmpty();
  }

  @Test
  void aChargeWeNeverRecordedIsMissingInTheEngine() {
    Result phantom =
        match(List.of(new Row("phantom-1", "", "charge", 5, 0, "INR", "succeeded", NOON)));
    expect(phantom, Kind.MISSING_IN_ENGINE);
    assertThat(phantom.differences().get(0).subject()).isEqualTo("charge:phantom-1");
    assertThat(phantom.differences().get(0).attemptId()).isNull();
  }

  @Test
  void aGhostSuccessWeBelieveFailedIsMissingInTheEngine() {
    for (String state : List.of("failed", "declined", "unknown", "pending")) {
      Result r =
          match(List.of(charge(10_000, 200, "succeeded", NOON)), ours(10_000, null, state, false));
      expect(r, Kind.MISSING_IN_ENGINE);
      assertThat(r.differences().get(0).attemptId()).isEqualTo(attempt);
      assertThat(r.differences().get(0).details()).containsEntry("engine_state", state);
    }
  }

  @Test
  void somethingVeryRecentIsLeftForTheNextRun_notReported() {
    Result r =
        match(
            List.of(charge(10_000, 200, "succeeded", CUTOFF.plusMillis(1))),
            ours(10_000, null, "unknown", false));
    expect(r);
    assertThat(r.undecided()).containsExactly("charge:" + attempt);
  }

  @Test
  void differentAmountsFeesOrCurrencies() {
    Movement m = ours(10_000, 200L, "succeeded", true);
    expect(match(List.of(charge(10_100, 200, "succeeded", NOON)), m), Kind.AMOUNT_MISMATCH);
    expect(match(List.of(charge(10_000, 201, "succeeded", NOON)), m), Kind.FEE_MISMATCH);
    expect(
        match(List.of(charge(9_000, 100, "succeeded", NOON)), m),
        Kind.AMOUNT_MISMATCH,
        Kind.FEE_MISMATCH);
    expect(
        match(
            List.of(
                new Row(attempt.toString(), "", "charge", 10_000, 200, "USD", "succeeded", NOON)),
            m),
        Kind.AMOUNT_MISMATCH);
    // a fee we were never told counts as zero in our books
    expect(
        match(
            List.of(charge(10_000, 200, "succeeded", NOON)), ours(10_000, null, "succeeded", true)),
        Kind.FEE_MISMATCH);
  }

  @Test
  void aRowReportedTwiceIsAnAmountMismatch() {
    Row r = charge(10_000, 0, "succeeded", NOON);
    expect(match(List.of(r, r), ours(10_000, 0L, "succeeded", true)), Kind.AMOUNT_MISMATCH);
  }

  @Test
  void disagreementAboutWhetherItHappened() {
    expect(
        match(List.of(charge(10_000, 200, "failed", NOON)), ours(10_000, 200L, "succeeded", true)),
        Kind.STATUS_MISMATCH);
    // both sides say no money moved
    expect(match(List.of(charge(10_000, 0, "failed", NOON)), ours(10_000, null, "failed", false)));
    expect(match(List.of(refundRow(300)), ourRefund(300, "failed", false)), Kind.STATUS_MISMATCH);
  }

  @Test
  void twoRefundsOfOneChargeAreToldApart() {
    UUID second = UUID.randomUUID();
    Row other =
        new Row(attempt.toString(), second.toString(), "refund", 700, 0, "INR", "succeeded", NOON);
    Result r = match(List.of(refundRow(300), other), ourRefund(300, "succeeded", true));
    expect(r, Kind.MISSING_IN_ENGINE);
    assertThat(r.differences().get(0).subject()).isEqualTo("reversal:" + second);
  }

  @Test
  void whatWeBookedButTheGatewayDoesNotReport() {
    Movement m = ours(10_000, 200L, "succeeded", true);
    Result r = ReconMatcher.match(List.of(), Map.of(), List.of(m), Set.of(), CUTOFF);
    expect(r, Kind.MISSING_AT_GATEWAY);
    assertThat(r.differences().get(0).attemptId()).isEqualTo(attempt);
    // reported on the neighbouring day: fine
    expect(ReconMatcher.match(List.of(), Map.of(), List.of(m), Set.of(m.subject()), CUTOFF));
  }
}
