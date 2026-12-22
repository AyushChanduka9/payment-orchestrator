package dev.payorch.routing;

import static org.assertj.core.api.Assertions.assertThat;

import dev.payorch.core.PaymentMethod;
import dev.payorch.routing.RoutingStats.Counts;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class StatsWindowTest {
  @Test
  void stopsAtTheAttemptLimit_newestFirst() {
    StatsWindow w = new StatsWindow(20_000, 5_000, 100);
    assertThat(w.sum(List.of(new Counts(60, 0), new Counts(0, 50), new Counts(0, 999))))
        .isEqualTo(new Counts(60, 50));
  }

  @Test
  void oldResultsExpire_andBothLevelsAreCounted() {
    AtomicLong now = new AtomicLong(1_000_000);
    RoutingStats s = new InMemoryRoutingStats(StatsWindow.defaults(), now::get);
    s.record("alpha", PaymentMethod.CARD, "nimbus", false);
    s.record("alpha", PaymentMethod.CARD, "vertex", true);
    var c = s.read(List.of("alpha"), PaymentMethod.CARD, "nimbus").get("alpha");
    assertThat(c.bank()).isEqualTo(new Counts(0, 1));
    assertThat(c.method()).isEqualTo(new Counts(1, 1));
    now.addAndGet(60_000);
    c = s.read(List.of("alpha"), PaymentMethod.CARD, "nimbus").get("alpha");
    assertThat(c.method()).isEqualTo(Counts.NONE);
  }
}
