package org.studentdiscounts.catalog.observability;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.studentdiscounts.catalog.events.CatalogEvents;
import org.studentdiscounts.catalog.events.WorkflowOutbox;
import org.studentdiscounts.catalog.model.OfferStatus;

@Component
public class CatalogBacklogMetrics implements MeterBinder {
  static final List<String> TOPICS = List.of(CatalogEvents.TOPIC, WorkflowOutbox.TOPIC);
  private static final Logger LOG = LoggerFactory.getLogger(CatalogBacklogMetrics.class);
  private final NamedParameterJdbcTemplate jdbc;
  private final Clock clock;
  private final Map<String, TopicBacklog> topics = new java.util.LinkedHashMap<>();
  private final Map<OfferStatus, AtomicLong> offers = new EnumMap<>(OfferStatus.class);
  private final AtomicLong publicationsWaiting = new AtomicLong();
  private final AtomicLong publicationsBlocked = new AtomicLong();
  private final AtomicLong quarantined = new AtomicLong();
  private final AtomicLong failedSamples = new AtomicLong();

  public CatalogBacklogMetrics(NamedParameterJdbcTemplate jdbc, Clock clock) {
    this.jdbc = jdbc;
    this.clock = clock;
    TOPICS.forEach(topic -> topics.put(topic, new TopicBacklog()));
    for (OfferStatus status : OfferStatus.values()) offers.put(status, new AtomicLong());
  }

  @Override
  public void bindTo(MeterRegistry registry) {
    topics.forEach((topic, backlog) -> {
      Gauge.builder("catalog.outbox.pending", backlog.pending, AtomicLong::get)
          .description("Outbox events not yet acknowledged by Kafka")
          .tag("topic", topic)
          .register(registry);
      Gauge.builder("catalog.outbox.failing", backlog.failing, AtomicLong::get)
          .description("Pending outbox events that already failed delivery at least once")
          .tag("topic", topic)
          .register(registry);
      Gauge.builder("catalog.outbox.oldest.age", backlog.oldestAgeSeconds, AtomicLong::get)
          .description("Age of the oldest pending outbox event")
          .baseUnit("seconds")
          .tag("topic", topic)
          .register(registry);
    });
    offers.forEach((status, count) ->
        Gauge.builder("catalog.offers", count, AtomicLong::get)
            .description("Offers by lifecycle status")
            .tag("status", status.name())
            .register(registry));
    Gauge.builder("catalog.publications.waiting", publicationsWaiting, AtomicLong::get)
        .description("Approved submissions not yet published by Catalog")
        .register(registry);
    Gauge.builder("catalog.publications.blocked", publicationsBlocked, AtomicLong::get)
        .description("Approved submissions that Catalog refused to publish")
        .register(registry);
    Gauge.builder("catalog.inbox.quarantined", quarantined, AtomicLong::get)
        .description("Malformed Submission records kept in quarantine")
        .register(registry);
    Gauge.builder("catalog.metrics.failed.samples", failedSamples, AtomicLong::get)
        .description("Backlog samples that could not read the database")
        .register(registry);
  }

  @Scheduled(
      fixedDelayString = "${catalog.metrics.sample-delay-ms:15000}",
      initialDelayString = "${catalog.metrics.sample-delay-ms:15000}")
  public void sample() {
    try {
      var now = Timestamp.from(clock.instant());
      topics
          .values()
          .forEach(backlog -> {
            backlog.pending.set(0);
            backlog.failing.set(0);
            backlog.oldestAgeSeconds.set(0);
          });
      jdbc.query(
          """
          SELECT topic,count(*),count(*) FILTER (WHERE delivery_failures>0),
            COALESCE(floor(extract(epoch FROM (:now - min(occurred_at)))),0)
          FROM catalog_outbox WHERE published_at IS NULL GROUP BY topic
          """,
          Map.of("now", now),
          rs -> {
            TopicBacklog backlog = topics.get(rs.getString(1));
            if (backlog == null) return;
            backlog.pending.set(rs.getLong(2));
            backlog.failing.set(rs.getLong(3));
            backlog.oldestAgeSeconds.set(Math.max(0, rs.getLong(4)));
          });
      offers.values().forEach(count -> count.set(0));
      jdbc.query(
          "SELECT status::text,count(*) FROM offers GROUP BY status",
          Map.of(),
          rs -> {
            offers.get(OfferStatus.valueOf(rs.getString(1))).set(rs.getLong(2));
          });
      jdbc.query(
          """
          SELECT count(*) FILTER (WHERE publication_outcome IS NULL),
                 count(*) FILTER (WHERE publication_outcome='BLOCKED')
          FROM catalog_submission_state WHERE status='APPROVED'
          """,
          Map.of(),
          rs -> {
            publicationsWaiting.set(rs.getLong(1));
            publicationsBlocked.set(rs.getLong(2));
          });
      quarantined.set(
          jdbc.getJdbcTemplate()
              .queryForObject("SELECT count(*) FROM catalog_inbox_quarantine", Long.class));
    } catch (DataAccessException unavailable) {
      failedSamples.incrementAndGet();
      LOG.warn(
          "Catalog backlog metrics sample failed; failureType={}",
          unavailable.getClass().getSimpleName());
    }
  }

  private static final class TopicBacklog {
    private final AtomicLong pending = new AtomicLong();
    private final AtomicLong failing = new AtomicLong();
    private final AtomicLong oldestAgeSeconds = new AtomicLong();
  }
}
