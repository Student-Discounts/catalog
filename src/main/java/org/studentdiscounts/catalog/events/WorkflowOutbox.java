package org.studentdiscounts.catalog.events;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.studentdiscounts.catalog.persistence.CatalogIds;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

@Service
public class WorkflowOutbox {
  public static final String TOPIC = "submission.workflow.v1";
  private final NamedParameterJdbcTemplate jdbc;
  private final ObjectMapper json;
  private final Clock clock;

  public WorkflowOutbox(NamedParameterJdbcTemplate jdbc, ObjectMapper json, Clock clock) {
    this.jdbc = jdbc;
    this.json = json;
    this.clock = clock;
  }

  public ObjectNode reviewedTuple(
      UUID submissionId, UUID versionId, int versionNo, int expectedRowVersion) {
    return json.createObjectNode()
        .put("submissionId", submissionId.toString())
        .put("versionId", versionId.toString())
        .put("versionNo", versionNo)
        .put("expectedRowVersion", expectedRowVersion);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public UUID record(
      String eventType, String correlationId, ObjectNode data, UUID firstPublicationVersionId) {
    UUID id = CatalogIds.newId();
    Instant now = clock.instant();
    ObjectNode event =
        json.createObjectNode()
            .put("eventId", id.toString())
            .put("eventType", eventType)
            .put("schemaVersion", 1)
            .put("producer", "catalog")
            .put("occurredAt", now.toString())
            .put("correlationId", correlationId);
    event.set("data", data);
    jdbc.update(
        """
        INSERT INTO catalog_outbox(id,version_id,topic,message_key,payload,occurred_at)
        VALUES(:id,:version,:topic,:key,cast(:payload as jsonb),:now)
        """,
        new MapSqlParameterSource()
            .addValue("id", id)
            .addValue("version", firstPublicationVersionId)
            .addValue("topic", TOPIC)
            .addValue("key", UUID.fromString(data.path("submissionId").asString()))
            .addValue("payload", json.writeValueAsString(event))
            .addValue("now", Timestamp.from(now)));
    return id;
  }
}
