package dev.payorch.queue;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;

/**
 * Amazon SQS. Redelivery ("visibility timeout") and the dead-letter queue are features of SQS; the
 * latter is configured with the queue, in Terraform, with the same {@link #MAX_DELIVERIES}.
 */
public class SqsQueue implements Queue {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final TypeReference<Map<String, String>> BODY = new TypeReference<>() {};

  private final SqsClient sqs;
  private final Map<String, String> urls;

  /**
   * @param urls topic name to queue URL
   */
  public SqsQueue(SqsClient sqs, Map<String, String> urls) {
    this.sqs = sqs;
    this.urls = Map.copyOf(urls);
  }

  @Override
  public void publish(String topic, Map<String, String> message) {
    String body;
    try {
      body = JSON.writeValueAsString(message);
    } catch (JsonProcessingException e) {
      throw new IllegalArgumentException(e);
    }
    sqs.sendMessage(b -> b.queueUrl(url(topic)).messageBody(body));
  }

  @Override
  public List<Received> receive(String topic, int max, Duration redeliverAfter) {
    // Waiting a moment for messages is cheaper than asking again and again: SQS bills per request.
    List<Message> messages =
        sqs.receiveMessage(b ->
                b.queueUrl(url(topic))
                    .maxNumberOfMessages(Math.min(max, 10)) // the most SQS gives at once
                    .visibilityTimeout((int) Math.max(1, redeliverAfter.toSeconds()))
                    .waitTimeSeconds(1))
            .messages();
    return messages.stream().map(m -> new Received(m.receiptHandle(), body(m))).toList();
  }

  /** Unreadable: no fields, so the consumer rejects it and it ends in the dead-letter queue. */
  private static Map<String, String> body(Message m) {
    try {
      return JSON.readValue(m.body(), BODY);
    } catch (JsonProcessingException e) {
      return Map.of();
    }
  }

  @Override
  public void ack(String topic, Received message) {
    sqs.deleteMessage(b -> b.queueUrl(url(topic)).receiptHandle(message.handle()));
  }

  private String url(String topic) {
    String url = urls.get(topic);
    if (url == null) throw new IllegalArgumentException("no SQS queue configured for " + topic);
    return url;
  }
}
