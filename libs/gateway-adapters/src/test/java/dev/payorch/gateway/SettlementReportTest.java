package dev.payorch.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import org.junit.jupiter.api.Test;

class SettlementReportTest {
  static final String H = SettlementReport.HEADER + "\n";
  static final String AT = "2026-01-01T10:00:00.000Z";

  @Test
  void readsChargesAndReversals_evenWithAwkwardMerchantReferences() {
    var r =
        SettlementReport.parse(
            H
                + "a1,,\"order, \"\"x\"\"\n2\",gw_1,charge,10000,200,INR,card,succeeded,"
                + AT
                + "\n"
                + "a1,r1,o,gw_1,refund,500,0,INR,card,succeeded,"
                + AT
                + "\n");
    assertThat(r.rows())
        .containsExactly(
            new SettlementReport.Row(
                "a1", "", "charge", 10_000, 200, "INR", "succeeded", Instant.parse(AT)),
            new SettlementReport.Row(
                "a1", "r1", "refund", 500, 0, "INR", "succeeded", Instant.parse(AT)));
    assertThat(SettlementReport.parse(H).rows()).isEmpty();
  }

  @Test
  void aDamagedFileIsRejectedWhole_neverPartlyRead() {
    String good = "a1,,o,gw_1,charge,10000,200,INR,card,succeeded," + AT + "\n";
    for (String bad :
        new String[] {
          "",
          "charge_id,amount\n",
          H + good + "a2,,o,gw_1,charge,ten,200,INR,card,succeeded," + AT + "\n",
          H + good + "a2,,o\n",
          H + good + good.substring(0, 60),
          H + good + "a2,,\"never closed\n",
        }) {
      assertThatThrownBy(() -> SettlementReport.parse(bad))
          .as(bad)
          .isInstanceOf(IllegalStateException.class);
    }
  }
}
