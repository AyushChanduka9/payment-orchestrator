package dev.payorch.worker;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.payorch.core.UuidV7Generator;
import dev.payorch.engine.testing.PostgresTestBase;
import dev.payorch.queue.Queue;
import dev.payorch.worker.merchant.MerchantWebhookConsumer;
import dev.payorch.worker.merchant.MerchantWebhookSender;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

/** What a merchant is told, how it can check who said it, and what happens when it is down. */
class MerchantWebhooksIT {
  private static final JdbcTemplate DB = PostgresTestBase.JDBC;
  private static final String TOPIC = "payorch.events";

  record Got(String body, String signature, String eventId) {}

  /** A queue in memory that hands a message out until it is acknowledged. */
  static class FakeQueue implements Queue {
    final Map<String, Map<String, String>> waiting = new LinkedHashMap<>();
    int acks;

    @Override
    public void publish(String topic, Map<String, String> message) {
      waiting.put(UUID.randomUUID().toString(), message);
    }

    @Override
    public List<Received> receive(String topic, int max, Duration redeliverAfter) {
      return waiting.entrySet().stream()
          .limit(max)
          .map(e -> new Received(e.getKey(), e.getValue()))
          .toList();
    }

    @Override
    public void ack(String topic, Received message) {
      acks++;
      waiting.remove(message.handle());
    }
  }

  static HttpServer server;
  static final List<Got> RECEIVED = Collections.synchronizedList(new ArrayList<>());
  static final Deque<Integer> ANSWERS = new ArrayDeque<>();
  static volatile long answerDelayMs;

  final FakeQueue queue = new FakeQueue();
  final MerchantWebhookConsumer consumer = new MerchantWebhookConsumer(DB, queue, TOPIC);

  static MerchantWebhookSender sender(boolean allowHttp, int maxTries) {
    return new MerchantWebhookSender(
        DB, allowHttp, Duration.ofMillis(300), Duration.ofSeconds(30), maxTries, 20);
  }

  @BeforeAll
  static void startMerchant() throws Exception {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.createContext(
        "/",
        ex -> {
          String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
          RECEIVED.add(
              new Got(
                  body,
                  ex.getRequestHeaders().getFirst("X-Payorch-Signature"),
                  ex.getRequestHeaders().getFirst("X-Payorch-Event-Id")));
          int status;
          synchronized (ANSWERS) {
            status = ANSWERS.isEmpty() ? 200 : ANSWERS.poll();
          }
          try {
            Thread.sleep(answerDelayMs);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          if (status / 100 == 3) ex.getResponseHeaders().add("Location", url("/elsewhere"));
          ex.sendResponseHeaders(status, -1);
          ex.close();
        });
    server.start();
  }

  @AfterAll
  static void stopMerchant() {
    server.stop(0);
  }

  static String url(String path) {
    return "http://127.0.0.1:" + server.getAddress().getPort() + path;
  }

  @BeforeEach
  void clean() {
    PostgresTestBase.deletePayments();
    RECEIVED.clear();
    ANSWERS.clear();
    answerDelayMs = 0;
    merchantUrl(url("/hook"));
  }

  @AfterEach
  void forgetUrl() {
    merchantUrl(null);
  }

  static void merchantUrl(String url) {
    DB.update("UPDATE merchants SET webhook_url = ? WHERE id = ?", url, PostgresTestBase.MERCHANT);
  }

  UUID paymentEvent(String type) {
    UUID[] ids = PostgresTestBase.paymentWithAttempt("created", "failed");
    return event(UuidV7Generator.generate(), ids[0], type);
  }

  UUID event(UUID eventId, UUID payment, String type) {
    queue.publish(
        TOPIC,
        Map.of(
            "event_id",
            eventId.toString(),
            "aggregate_id",
            payment.toString(),
            "type",
            type,
            "payload",
            "{\"payment_id\":\"" + payment + "\",\"state\":\"captured\"}"));
    return eventId;
  }

  static Map<String, Object> row(UUID event) {
    return DB.queryForMap("SELECT * FROM merchant_webhooks WHERE event_id = ?", event);
  }

  static void makeDue() {
    DB.update("UPDATE merchant_webhooks SET next_try_at = now() WHERE state = 'pending'");
  }

  static String hmac(String text) throws Exception {
    Mac mac = Mac.getInstance("HmacSHA256");
    mac.init(
        new SecretKeySpec("whsec_merchant_dev".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
    return HexFormat.of().formatHex(mac.doFinal(text.getBytes(StandardCharsets.UTF_8)));
  }

  @Test
  void theMerchantGetsTheEvent_signedSoThatItCanCheckWhoSentItAndWhen() throws Exception {
    UUID event = paymentEvent("payment.captured");
    consumer.runOnce();
    assertThat(sender(true, 5).runOnce()).isEqualTo(1);

    Got got = RECEIVED.get(0);
    var json = new ObjectMapper().readTree(got.body());
    assertThat(json.path("id").asText()).isEqualTo(event.toString()).isEqualTo(got.eventId());
    assertThat(json.path("type").asText()).isEqualTo("payment.captured");
    assertThat(json.path("data").path("state").asText()).isEqualTo("captured");

    String time = got.signature().replaceAll("^t=(\\d+),v1=.*", "$1");
    assertThat(Long.parseLong(time))
        .as("signed now, so an old message cannot be replayed later")
        .isBetween(System.currentTimeMillis() / 1000 - 60, System.currentTimeMillis() / 1000 + 5);
    assertThat(got.signature()).isEqualTo("t=" + time + ",v1=" + hmac(time + "." + got.body()));
    assertThat(row(event)).containsEntry("state", "delivered").containsEntry("tries", 1);
  }

  @Test
  void anEventTheQueueDeliversTwiceIsSentOnce() {
    UUID payment = PostgresTestBase.paymentWithAttempt("created", "failed")[0];
    UUID id = UuidV7Generator.generate();
    event(id, payment, "payment.captured");
    event(id, payment, "payment.captured");
    consumer.runOnce();
    sender(true, 5).runOnce();
    consumer.runOnce();
    makeDue();
    sender(true, 5).runOnce();
    assertThat(RECEIVED).hasSize(1);
    assertThat(queue.waiting).isEmpty();
  }

  @Test
  void ifTheEventCannotBeStoredItIsNotAcknowledged_soItIsNotLost() {
    event(UuidV7Generator.generate(), UUID.randomUUID(), "payment.captured"); // no such payment
    UUID good = paymentEvent("payment.failed");
    consumer.runOnce();
    assertThat(row(good)).containsEntry("state", "pending"); // the bad one did not stop it
    assertThat(queue.waiting).hasSize(1);
    assertThat(queue.acks).isEqualTo(1);
  }

  @Test
  void aMerchantWithoutAUrlIsSimplyNotTold() {
    merchantUrl(null);
    paymentEvent("payment.captured");
    consumer.runOnce();
    assertThat(queue.waiting).isEmpty();
    assertThat(DB.queryForObject("SELECT count(*) FROM merchant_webhooks", Integer.class)).isZero();
  }

  @Test
  void aMerchantThatIsDownGetsTheSameEventLater() {
    ANSWERS.addAll(List.of(500, 503));
    UUID event = paymentEvent("payment.captured");
    consumer.runOnce();
    MerchantWebhookSender sender = sender(true, 5);
    sender.runOnce();
    assertThat(row(event))
        .containsEntry("state", "pending")
        .containsEntry("last_error", "HTTP 500");
    assertThat(sender.runOnce()).as("not again at once: it has to wait").isZero();
    makeDue();
    sender.runOnce();
    makeDue();
    sender.runOnce();
    assertThat(row(event)).containsEntry("state", "delivered").containsEntry("tries", 3);
    assertThat(RECEIVED).extracting(Got::body).containsOnly(RECEIVED.get(0).body()).hasSize(3);
  }

  @Test
  void aMerchantThatNeverAnswersDoesNotHangTheSender_andEndsAsDead() {
    answerDelayMs = 2_000;
    UUID event = paymentEvent("payment.captured");
    consumer.runOnce();
    MerchantWebhookSender sender = sender(true, 2);
    long start = System.nanoTime();
    sender.runOnce();
    assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(1_500));
    makeDue();
    sender.runOnce();
    assertThat(row(event)).containsEntry("state", "dead").containsEntry("tries", 2);
    makeDue();
    assertThat(sender.runOnce()).as("dead stays dead").isZero();
  }

  @Test
  void aSenderThatDiesHalfwayIsReplacedByTheNextTry() {
    UUID event = paymentEvent("payment.captured");
    consumer.runOnce();
    // As if another worker had claimed it and then crashed: tried once, lease still running.
    DB.update("UPDATE merchant_webhooks SET tries = 1, next_try_at = now() + interval '1 second'");
    assertThat(sender(true, 5).runOnce()).isZero();
    makeDue();
    assertThat(sender(true, 5).runOnce()).isEqualTo(1);
    assertThat(row(event)).containsEntry("state", "delivered").containsEntry("tries", 2);
  }

  @Test
  void aRedirectIsNotFollowed_becauseItCouldPointIntoOurOwnNetwork() {
    ANSWERS.add(302);
    UUID event = paymentEvent("payment.captured");
    consumer.runOnce();
    sender(true, 5).runOnce();
    assertThat(RECEIVED).hasSize(1);
    assertThat(row(event)).containsEntry("last_error", "HTTP 302");
  }

  @Test
  void withoutTheLocalSwitchOnlyHttpsUrlsAreCalled() {
    UUID event = paymentEvent("payment.captured");
    consumer.runOnce();
    sender(false, 5).runOnce();
    assertThat(RECEIVED).isEmpty();
    assertThat(row(event)).containsEntry("state", "dead");
    assertThat((String) row(event).get("last_error")).contains("https");
  }
}
