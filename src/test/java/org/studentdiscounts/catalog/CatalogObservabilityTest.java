package org.studentdiscounts.catalog;

import static org.assertj.core.api.Assertions.*;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.studentdiscounts.catalog.model.*;
import org.studentdiscounts.catalog.observability.CatalogBacklogMetrics;
import org.studentdiscounts.catalog.persistence.CatalogRepository;
import org.studentdiscounts.catalog.publication.CatalogPublicationService;
import org.studentdiscounts.catalog.publication.ReviewedSubmission;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "catalog.expiration.enabled=false",
      "catalog.bootstrap.enabled=false",
      "catalog.metrics.sample-delay-ms=3600000"
    })
class CatalogObservabilityTest {
  static final PostgreSQLContainer DATABASE =
      new PostgreSQLContainer(
              DockerImageName.parse(
                      System.getProperty("catalog.test.image", "postgis/postgis:17-3.5"))
                  .asCompatibleSubstituteFor("postgres"))
          .withStartupTimeout(Duration.ofMinutes(3))
          .withCreateContainerCmdModifier(command -> command.withPlatform("linux/amd64"));

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry registry) {
    DATABASE.start();
    registry.add("spring.datasource.url", DATABASE::getJdbcUrl);
    registry.add("spring.datasource.username", DATABASE::getUsername);
    registry.add("spring.datasource.password", DATABASE::getPassword);
  }

  @AfterAll
  static void shutdown() {
    DATABASE.stop();
  }

  @TestConfiguration
  static class FixedTime {
    @Bean
    @Primary
    Clock testClock() {
      return Clock.fixed(Instant.parse("2026-11-06T10:00:00Z"), ZoneOffset.UTC);
    }
  }

  @Autowired CatalogRepository catalog;
  @Autowired CatalogPublicationService publications;
  @Autowired CatalogBacklogMetrics metrics;
  @Autowired NamedParameterJdbcTemplate jdbc;
  @Autowired ObjectMapper json;
  @LocalServerPort int port;

  @BeforeEach
  void clean() {
    jdbc.getJdbcTemplate()
        .execute(
            "TRUNCATE"
                + " catalog_submission_notices,catalog_lifecycle_actions,catalog_inbox_quarantine,"
                + "catalog_submission_inbox,catalog_submission_state,catalog_submission_versions,"
                + "catalog_submission_metadata,catalog_outbox,catalog_offer_snapshots,catalog_publications,offer_schedule,offers,places,categories"
                + " CASCADE");
    catalog.saveCategory(new Category("cafe", "Кафе", 1, true));
  }

  @Test
  void livenessAndReadinessProbesReportUpWithDatabase() throws Exception {
    var liveness = get("/actuator/health/liveness", null);
    assertThat(liveness.statusCode()).isEqualTo(200);
    assertThat(json.readTree(liveness.body()).path("status").asString()).isEqualTo("UP");
    var readiness = get("/actuator/health/readiness", null);
    assertThat(readiness.statusCode()).isEqualTo(200);
    assertThat(json.readTree(readiness.body()).path("status").asString()).isEqualTo("UP");
    assertThat(readiness.body()).doesNotContain("jdbc:", "postgres");
  }

  @Test
  void everyResponseCarriesCorrelationIdFromGatewayOrGeneratedOne() throws Exception {
    var supplied = get("/api/v1/catalog/places/" + UUID.randomUUID(), "gateway-trace-7");
    assertThat(supplied.statusCode()).isEqualTo(404);
    assertThat(supplied.headers().firstValue("X-Correlation-ID")).contains("gateway-trace-7");
    assertThat(json.readTree(supplied.body()).path("correlationId").asString())
        .isEqualTo("gateway-trace-7");

    var generated = get("/api/v1/catalog/places/" + UUID.randomUUID(), null);
    String id = generated.headers().firstValue("X-Correlation-ID").orElseThrow();
    assertThat(UUID.fromString(id).toString()).isEqualTo(id);
    assertThat(json.readTree(generated.body()).path("correlationId").asString()).isEqualTo(id);

    var health = get("/actuator/health", "probe-1");
    assertThat(health.headers().firstValue("X-Correlation-ID")).contains("probe-1");
    var unauthorized = get("/api/v1/catalog/moderation/offers/" + UUID.randomUUID(), "mod-1");
    assertThat(unauthorized.statusCode()).isEqualTo(401);
    assertThat(unauthorized.headers().firstValue("X-Correlation-ID")).contains("mod-1");
    assertThat(json.readTree(unauthorized.body()).path("correlationId").asString())
        .isEqualTo("mod-1");
  }

  @Test
  void backlogMetricsExposeQueuesAgesAndOfferStatuses() throws Exception {
    var published = publications.publish(newPlace(2));
    jdbc.update(
        "UPDATE offers SET status='SUSPENDED' WHERE id=:id",
        Map.of("id", published.offerIds().getFirst()));
    jdbc.update(
        """
        UPDATE catalog_outbox SET occurred_at=occurred_at - interval '90 seconds',
          delivery_failures=2 WHERE topic='submission.workflow.v1'
        """,
        Map.of());
    jdbc.update(
        """
        INSERT INTO catalog_submission_state(submission_id,status,publication_outcome)
        VALUES(:waiting,'APPROVED',NULL),(:blocked,'APPROVED','BLOCKED'),(:done,'PUBLISHED',NULL)
        """,
        Map.of(
            "waiting", UUID.randomUUID(), "blocked", UUID.randomUUID(), "done", UUID.randomUUID()));
    jdbc.update(
        """
        INSERT INTO catalog_inbox_quarantine(topic,partition_no,record_offset,failure_type)
        VALUES('submission.events.v1',0,42,'IllegalArgumentException')
        """,
        Map.of());

    metrics.sample();
    String scrape = get("/actuator/prometheus", null).body();

    assertThat(gauge(scrape, "catalog_outbox_pending", "topic=\"submission.workflow.v1\""))
        .isEqualTo(1.0);
    assertThat(gauge(scrape, "catalog_outbox_failing", "topic=\"submission.workflow.v1\""))
        .isEqualTo(1.0);
    assertThat(
            gauge(scrape, "catalog_outbox_oldest_age_seconds", "topic=\"submission.workflow.v1\""))
        .isEqualTo(90.0);
    assertThat(gauge(scrape, "catalog_outbox_pending", "topic=\"catalog.search.events\""))
        .isEqualTo(1.0);
    assertThat(gauge(scrape, "catalog_outbox_failing", "topic=\"catalog.search.events\""))
        .isEqualTo(0.0);
    assertThat(gauge(scrape, "catalog_offers", "status=\"ACTIVE\"")).isEqualTo(1.0);
    assertThat(gauge(scrape, "catalog_offers", "status=\"SUSPENDED\"")).isEqualTo(1.0);
    assertThat(gauge(scrape, "catalog_offers", "status=\"ARCHIVED\"")).isEqualTo(0.0);
    assertThat(gauge(scrape, "catalog_publications_waiting", null)).isEqualTo(1.0);
    assertThat(gauge(scrape, "catalog_publications_blocked", null)).isEqualTo(1.0);
    assertThat(gauge(scrape, "catalog_inbox_quarantined", null)).isEqualTo(1.0);
    assertThat(gauge(scrape, "catalog_metrics_failed_samples", null)).isEqualTo(0.0);

    jdbc.update("UPDATE catalog_outbox SET published_at=now()", Map.of());
    metrics.sample();
    String drained = get("/actuator/prometheus", null).body();
    assertThat(gauge(drained, "catalog_outbox_pending", "topic=\"submission.workflow.v1\""))
        .isEqualTo(0.0);
    assertThat(
            gauge(drained, "catalog_outbox_oldest_age_seconds", "topic=\"submission.workflow.v1\""))
        .isEqualTo(0.0);
  }

  @Test
  void httpLatencyIsPublishedAsHistogramPerRouteTemplate() throws Exception {
    get("/api/v1/catalog/places/" + UUID.randomUUID(), null);
    String scrape = get("/actuator/prometheus", null).body();
    assertThat(scrape)
        .containsPattern(
            "http_server_requests_seconds_bucket\\{[^}]*status=\"404\",uri=\"/api/v1/catalog/places/\\{id\\}\",le=\"\\+Inf\"\\}"
                + " [1-9]");
    assertThat(scrape).doesNotContainPattern("uri=\"/api/v1/catalog/places/[0-9a-f]{8}-");
  }

  double gauge(String scrape, String name, String label) {
    var line =
        Pattern.compile(
            "^" + Pattern.quote(name) + "(\\{[^}]*\\})? ([-+0-9.eE]+|NaN)$", Pattern.MULTILINE);
    var matcher = line.matcher(scrape);
    while (matcher.find()) {
      String labels = matcher.group(1) == null ? "" : matcher.group(1);
      if (label == null || labels.contains(label)) return Double.parseDouble(matcher.group(2));
    }
    throw new AssertionError(name + " " + label + " not found in scrape");
  }

  HttpResponse<String> get(String path, String correlationId) throws Exception {
    var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET();
    if (correlationId != null) request.header("X-Correlation-ID", correlationId);
    try (var http = HttpClient.newHttpClient()) {
      return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
  }

  ReviewedSubmission newPlace(int offers) {
    return new ReviewedSubmission(
        UUID.randomUUID(),
        UUID.randomUUID(),
        1,
        4,
        ReviewedSubmission.Type.NEW_PLACE,
        new CardSnapshot(
            new PlaceData(
                null,
                "Кофейня «Зерно»",
                "Санкт-Петербург",
                "Кронверкский пр., 49",
                new Location(59.9571, 30.3083),
                "cafe"),
            java.util.stream.IntStream.range(0, offers)
                .mapToObj(i ->
                    new OfferData(
                        null,
                        "Скидка " + i,
                        DiscountType.PERCENT,
                        new BigDecimal("15"),
                        new Source(SourceType.WEBSITE, "https://example.com/students", null),
                        LocalDate.of(2026, 11, 1),
                        LocalDate.of(2026, 12, 31),
                        List.of()))
                .toList(),
            List.of()),
        "Europe/Moscow",
        null,
        null,
        "observability-test");
  }
}
