package org.studentdiscounts.catalog.integration;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.studentdiscounts.catalog.observability.CorrelationScope;
import tools.jackson.databind.ObjectMapper;

@Component
@ConditionalOnProperty(name = "catalog.submission.enabled", havingValue = "true")
public class SubmissionListener {
  private final SubmissionInbox inbox;
  private final InboxQuarantine quarantine;
  private final ObjectMapper json;

  public SubmissionListener(SubmissionInbox inbox, InboxQuarantine quarantine, ObjectMapper json) {
    this.inbox = inbox;
    this.quarantine = quarantine;
    this.json = json;
  }

  @KafkaListener(
      topics = {SubmissionInbox.EVENTS, SubmissionInbox.METADATA},
      containerFactory = "catalogSubmissionListenerFactory",
      groupId = "${catalog.submission.group-id:catalog-publication-v1}")
  public void receive(ConsumerRecord<String, String> record) {
    try (var ignored = CorrelationScope.open(correlationOf(record.value()))) {
      inbox.accept(record.topic(), record.key(), record.value());
    } catch (IllegalArgumentException
        | tools.jackson.core.JacksonException
        | org.springframework.dao.DuplicateKeyException invalid) {
      quarantine.save(record, invalid);
    }
  }

  private String correlationOf(String body) {
    try {
      String correlation = json.readTree(body).path("correlationId").asString("");
      return correlation.matches("[A-Za-z0-9._:-]{1,64}") ? correlation : null;
    } catch (RuntimeException unreadable) {
      return null;
    }
  }
}
