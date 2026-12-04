package org.studentdiscounts.catalog.lifecycle;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.studentdiscounts.catalog.events.WorkflowOutbox;

@Service
public class SubmissionNotices {
  static final String SUSPENDED_EVENT = "SubmissionSuspended";
  static final String ARCHIVED_EVENT = "SubmissionArchived";
  static final String FALLBACK_REASON = "CATALOG_VISIBILITY_CHANGED";
  private final NamedParameterJdbcTemplate jdbc;
  private final WorkflowOutbox workflow;
  private final Clock clock;

  public SubmissionNotices(NamedParameterJdbcTemplate jdbc, WorkflowOutbox workflow, Clock clock) {
    this.jdbc = jdbc;
    this.workflow = workflow;
    this.clock = clock;
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void refreshVersions(Collection<UUID> versionIds) {
    if (versionIds.isEmpty()) return;
    jdbc.query(
            """
            SELECT DISTINCT submission_id FROM catalog_publications
            WHERE version_id IN (:versions) AND published_at IS NOT NULL ORDER BY submission_id
            """,
            Map.of("versions", versionIds),
            (rs, n) -> rs.getObject(1, UUID.class))
        .forEach(this::refresh);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public boolean refresh(UUID submissionId) {
    var states =
        jdbc.query(
            """
            SELECT version_id,version_no,status,row_version,correlation_id
            FROM catalog_submission_state WHERE submission_id=:id FOR UPDATE
            """,
            Map.of("id", submissionId),
            (rs, n) ->
                new KnownSubmission(
                    rs.getObject(1, UUID.class),
                    rs.getObject(2, Integer.class),
                    rs.getString(3),
                    rs.getObject(4, Integer.class),
                    rs.getString(5)));
    if (states.isEmpty()) return false;
    KnownSubmission known = states.getFirst();
    if (known.versionId() == null || known.versionNo() == null || known.rowVersion() == null)
      return false;
    String eventType =
        switch (standing(known.versionId())) {
          case SUSPENDED -> "PUBLISHED".equals(known.status()) ? SUSPENDED_EVENT : null;
          case ARCHIVED ->
              Set.of("PUBLISHED", "SUSPENDED").contains(known.status()) ? ARCHIVED_EVENT : null;
          case NONE, PUBLISHED -> null;
        };
    if (eventType == null || alreadyNotified(submissionId, known.rowVersion())) return false;
    Cause cause = latestCause(known.versionId(), eventType);
    var data =
        workflow
            .reviewedTuple(submissionId, known.versionId(), known.versionNo(), known.rowVersion())
            .put("reason", cause.reason());
    String correlation =
        cause.correlationId() != null
            ? cause.correlationId()
            : known.correlationId() != null ? known.correlationId() : UUID.randomUUID().toString();
    workflow.record(eventType, correlation, data, null);
    jdbc.update(
        """
        INSERT INTO catalog_submission_notices(submission_id,event_type,row_version,sent_at)
        VALUES(:id,:type,:row,:now)
        ON CONFLICT(submission_id) DO UPDATE SET event_type=excluded.event_type,
          row_version=excluded.row_version,sent_at=excluded.sent_at
        """,
        new MapSqlParameterSource()
            .addValue("id", submissionId)
            .addValue("type", eventType)
            .addValue("row", known.rowVersion())
            .addValue("now", Timestamp.from(clock.instant())));
    return true;
  }

  PublicationStanding standing(UUID versionId) {
    return jdbc.queryForObject(
        """
        SELECT count(*) FILTER (WHERE status IN ('ACTIVE','EXPIRED')),
               count(*) FILTER (WHERE status='SUSPENDED'),
               count(*)
        FROM offers WHERE approved_version_id=:version
        """,
        Map.of("version", versionId),
        (rs, n) -> PublicationStanding.of(rs.getInt(1), rs.getInt(2), rs.getInt(3)));
  }

  private boolean alreadyNotified(UUID submissionId, int rowVersion) {
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            """
            SELECT EXISTS(SELECT 1 FROM catalog_submission_notices
              WHERE submission_id=:id AND row_version=:row)
            """,
            Map.of("id", submissionId, "row", rowVersion),
            Boolean.class));
  }

  private Cause latestCause(UUID versionId, String eventType) {
    String status = eventType.equals(SUSPENDED_EVENT) ? "SUSPENDED" : "ARCHIVED";
    return jdbc
        .query(
            """
            SELECT reason,correlation_id FROM catalog_lifecycle_actions
            WHERE approved_version_id=:version AND to_status=cast(:status as offer_status)
            ORDER BY occurred_at DESC,id DESC LIMIT 1
            """,
            Map.of("version", versionId, "status", status),
            (rs, n) -> new Cause(rs.getString(1), rs.getString(2)))
        .stream()
        .findFirst()
        .orElse(new Cause(FALLBACK_REASON, null));
  }

  private record KnownSubmission(
      UUID versionId, Integer versionNo, String status, Integer rowVersion, String correlationId) {}

  private record Cause(String reason, String correlationId) {}
}
