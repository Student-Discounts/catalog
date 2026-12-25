package org.studentdiscounts.catalog;

import static org.assertj.core.api.Assertions.*;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.studentdiscounts.catalog.integration.ApprovedPublicationWorker;
import org.studentdiscounts.catalog.integration.SubmissionInbox;
import org.studentdiscounts.catalog.integration.SubmissionPayloadHash;
import org.studentdiscounts.catalog.model.*;
import org.studentdiscounts.catalog.persistence.CatalogRepository;
import org.studentdiscounts.catalog.publication.ReviewedSubmission;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"catalog.expiration.enabled=false", "catalog.bootstrap.enabled=false"})
class OfferLifecycleTest {
  static final String ISSUER = "http://auth.test";
  static final UUID MODERATOR = UUID.fromString("8d1f6c2e-3b4a-4f0e-9a51-2c7e5d9b1a00");
  static final RSAKey SIGNING_KEY = rsaKey("catalog-test-key");
  static final RSAKey FOREIGN_KEY = rsaKey("foreign-key");
  static final AtomicBoolean AUTH_AVAILABLE = new AtomicBoolean(true);
  static final HttpServer AUTH = jwksServer();
  static final PostgreSQLContainer DATABASE =
      new PostgreSQLContainer(
              DockerImageName.parse(
                      System.getProperty("catalog.test.image", "postgis/postgis:17-3.5"))
                  .asCompatibleSubstituteFor("postgres"))
          .withStartupTimeout(Duration.ofMinutes(3))
          .withCreateContainerCmdModifier(command -> command.withPlatform("linux/amd64"));

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    DATABASE.start();
    registry.add("spring.datasource.url", DATABASE::getJdbcUrl);
    registry.add("spring.datasource.username", DATABASE::getUsername);
    registry.add("spring.datasource.password", DATABASE::getPassword);
    registry.add("spring.security.oauth2.resourceserver.jwt.issuer-uri", () -> ISSUER);
    registry.add(
        "spring.security.oauth2.resourceserver.jwt.jwk-set-uri",
        () -> "http://127.0.0.1:" + AUTH.getAddress().getPort() + "/.well-known/jwks.json");
  }

  @AfterAll
  static void shutdown() {
    AUTH.stop(0);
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
  @Autowired NamedParameterJdbcTemplate jdbc;
  @Autowired ObjectMapper json;
  @Autowired SubmissionInbox inbox;
  @Autowired ApprovedPublicationWorker worker;
  @Autowired TransactionTemplate tx;
  @LocalServerPort int port;

  @BeforeEach
  void clean() {
    AUTH_AVAILABLE.set(true);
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
  void moderationRoutesAcceptOnlyValidTokensWithReportReviewPermission() throws Exception {
    UUID offer = published(newPlace(1)).offers().getFirst();
    String path = "/api/v1/catalog/moderation/offers/" + offer;

    var anonymous = call("GET", path, null, null);
    assertProblem(anonymous, 401, "UNAUTHORIZED");
    assertThat(anonymous.headers().firstValue("WWW-Authenticate").orElse("")).startsWith("Bearer");
    var anonymousCommand = call("POST", path + "/suspend", null, "{\"reason\":\"spam\"}");
    assertProblem(anonymousCommand, 401, "UNAUTHORIZED");
    assertThat(anonymousCommand.headers().firstValue("WWW-Authenticate").orElse(""))
        .startsWith("Bearer");
    assertProblem(
        call("POST", path + "/suspend", token(claims("STUDENT")), "{\"reason\":\"spam\"}"),
        403,
        "FORBIDDEN");
    assertProblem(call("GET", path, token(claims("STUDENT")), null), 403, "FORBIDDEN");
    assertProblem(
        call("GET", path, token(claims("MODERATOR").issuer("http://other-auth")), null),
        401,
        "UNAUTHORIZED");
    assertProblem(
        call("GET", path, token(claims("MODERATOR").audience("another-api")), null),
        401,
        "UNAUTHORIZED");
    assertProblem(
        call(
            "GET",
            path,
            token(
                claims("MODERATOR")
                    .issueTime(Date.from(Instant.now().minusSeconds(900)))
                    .expirationTime(Date.from(Instant.now().minusSeconds(600)))),
            null),
        401,
        "UNAUTHORIZED");
    assertProblem(
        call("GET", path, sign(FOREIGN_KEY, claims("MODERATOR").build()), null),
        401,
        "UNAUTHORIZED");
    assertProblem(
        call("GET", path, token(claims("MODERATOR").subject("not-a-uuid")), null),
        401,
        "UNAUTHORIZED");
    assertProblem(
        call("GET", path, token(claims("MODERATOR").claim("sid", "session")), null),
        401,
        "UNAUTHORIZED");
    assertProblem(
        call("GET", path, token(claims("MODERATOR").claim("roles", "MODERATOR")), null),
        401,
        "UNAUTHORIZED");
    assertProblem(
        call("GET", path, token(claims("MODERATOR").expirationTime(null)), null),
        401,
        "UNAUTHORIZED");
    assertProblem(
        call("GET", path, token(claims("MODERATOR").claim("sid", null)), null),
        401,
        "UNAUTHORIZED");
    assertProblem(
        call("GET", path, token(claims("MODERATOR").claim("roles", null)), null),
        401,
        "UNAUTHORIZED");

    assertThat(call("GET", path, token(claims("FUTURE_ROLE", "MODERATOR")), null).statusCode())
        .isEqualTo(200);
    assertThat(call("GET", path, token(claims("SENIOR_MODERATOR")), null).statusCode())
        .isEqualTo(200);

    var publicCard =
        call(
            "GET",
            "/api/v1/catalog/places/" + catalog.offer(offer).orElseThrow().placeId(),
            "expired-or-broken-token",
            null);
    assertThat(publicCard.statusCode()).isEqualTo(200);
  }

  @Test
  @Order(1)
  void unavailableAuthKeysAreReportedAsDependencyFailure() throws Exception {
    UUID offer = published(newPlace(1)).offers().getFirst();
    AUTH_AVAILABLE.set(false);
    var response =
        call("GET", "/api/v1/catalog/moderation/offers/" + offer, token(claims("MODERATOR")), null);
    assertProblem(response, 503, "DEPENDENCY_UNAVAILABLE");
  }

  @Test
  void suspensionHidesOfferAndNotifiesSubmissionAndSearchOnce() throws Exception {
    var publication = published(newPlace(1));
    UUID offer = publication.offers().getFirst();
    int searchEventsBefore = outbox("catalog.search.events").size();

    var result = moderate("suspend", "offers", offer, "Скидка не подтвердилась при звонке", 200);
    assertThat(result.path("changes")).hasSize(1);
    assertThat(result.path("changes").get(0).path("previousStatus").asString()).isEqualTo("ACTIVE");
    assertThat(result.path("changes").get(0).path("status").asString()).isEqualTo("SUSPENDED");
    assertThat(catalog.offer(offer).orElseThrow().status()).isEqualTo(OfferStatus.SUSPENDED);
    assertThat(catalog.offer(offer).orElseThrow().rowVersion()).isEqualTo(1);
    assertThat(
            call("GET", "/api/v1/catalog/places/" + publication.placeId(), null, null).statusCode())
        .isEqualTo(404);

    var search = outbox("catalog.search.events");
    assertThat(search).hasSize(searchEventsBefore + 1);
    assertThat(search.getLast().path("data").path("offers").get(0).path("status").asString())
        .isEqualTo("SUSPENDED");

    var notice = workflowEvents("SubmissionSuspended");
    assertThat(notice).hasSize(1);
    var data = notice.getFirst().path("data");
    assertThat(notice.getFirst().path("producer").asString()).isEqualTo("catalog");
    assertThat(notice.getFirst().path("correlationId").asString()).isEqualTo("moderator-request-1");
    assertThat(data.path("submissionId").asString())
        .isEqualTo(publication.command().submissionId().toString());
    assertThat(data.path("versionId").asString())
        .isEqualTo(publication.command().versionId().toString());
    assertThat(data.path("versionNo").asInt()).isEqualTo(1);
    assertThat(data.path("expectedRowVersion").asInt()).isEqualTo(5);
    assertThat(data.path("reason").asString()).isEqualTo("Скидка не подтвердилась при звонке");
    assertThat(propertyNames(data))
        .containsExactlyInAnyOrder(
            "submissionId", "versionId", "versionNo", "expectedRowVersion", "reason");

    assertThat(moderate("suspend", "offers", offer, "Повтор", 200).path("changes")).isEmpty();
    assertThat(workflowEvents("SubmissionSuspended")).hasSize(1);
    assertThat(outbox("catalog.search.events")).hasSize(searchEventsBefore + 1);

    var audit =
        jdbc.queryForMap(
            "SELECT action,actor_id,reason,correlation_id FROM catalog_lifecycle_actions",
            Map.of());
    assertThat(audit.get("action")).isEqualTo("SUSPEND");
    assertThat(audit.get("actor_id")).isEqualTo(MODERATOR);
    assertThat(audit.get("correlation_id")).isEqualTo("moderator-request-1");
  }

  @Test
  void noticeWaitsUntilCatalogKnowsSubmissionIsPublished() throws Exception {
    var command = newPlace(1);
    receive(versionEvent(command, "SubmissionSubmitted", 1));
    receive(metadataEvent(command));
    receive(statusEvent(command, 2, "IN_REVIEW", "APPROVED", 4));
    assertThat(worker.publishBatch(10)).isEqualTo(1);
    UUID offer = publishedOffers(command).getFirst();

    moderate("suspend", "offers", offer, "Жалоба подтверждена", 200);
    assertThat(workflowEvents("SubmissionSuspended")).isEmpty();

    var publishedStatus = statusEvent(command, 3, "APPROVED", "PUBLISHED", 5);
    receive(publishedStatus);
    assertThat(workflowEvents("SubmissionSuspended")).hasSize(1);
    assertThat(
            workflowEvents("SubmissionSuspended")
                .getFirst()
                .path("data")
                .path("expectedRowVersion")
                .asInt())
        .isEqualTo(5);
    receive(publishedStatus);
    assertThat(workflowEvents("SubmissionSuspended")).hasSize(1);
  }

  @Test
  void partialSuspensionKeepsSubmissionPublishedAndCanBeRestored() throws Exception {
    var publication = published(newPlace(2));
    UUID first = publication.offers().get(0);
    UUID second = publication.offers().get(1);

    moderate("suspend", "offers", first, "Проверяем первую акцию", 200);
    assertThat(workflowEvents("SubmissionSuspended")).isEmpty();
    var card = body(call("GET", "/api/v1/catalog/places/" + publication.placeId(), null, null));
    assertThat(card.path("offers")).hasSize(1);
    assertThat(card.path("offers").get(0).path("id").asString()).isEqualTo(second.toString());

    var restored = moderate("restore", "offers", first, "Акция подтверждена", 200);
    assertThat(restored.path("changes").get(0).path("status").asString()).isEqualTo("ACTIVE");
    assertThat(
            body(call("GET", "/api/v1/catalog/places/" + publication.placeId(), null, null))
                .path("offers"))
        .hasSize(2);

    moderate("suspend", "offers", first, "Обе акции под вопросом", 200);
    assertThat(workflowEvents("SubmissionSuspended")).isEmpty();
    moderate("suspend", "offers", second, "Обе акции под вопросом", 200);
    assertThat(workflowEvents("SubmissionSuspended")).hasSize(1);

    var rejected = moderateRaw("restore", "offers", first, "Вернуть без модерации");
    assertProblem(rejected, 409, "REOPEN_REQUIRED");
    assertThat(catalog.offer(first).orElseThrow().status()).isEqualTo(OfferStatus.SUSPENDED);
  }

  @Test
  void archiveAfterSuspensionWaitsForSubmissionToConfirmSuspension() throws Exception {
    var publication = published(newPlace(1));
    UUID offer = publication.offers().getFirst();
    moderate("suspend", "offers", offer, "Проверяем", 200);
    moderate("archive", "offers", offer, "Заведение закрылось", 200);
    assertThat(workflowEvents("SubmissionArchived")).isEmpty();

    receive(statusEvent(publication.command(), 4, "PUBLISHED", "SUSPENDED", 6));
    var archived = workflowEvents("SubmissionArchived");
    assertThat(archived).hasSize(1);
    assertThat(archived.getFirst().path("data").path("expectedRowVersion").asInt()).isEqualTo(6);
    assertThat(archived.getFirst().path("data").path("reason").asString())
        .isEqualTo("Заведение закрылось");

    assertProblem(moderateRaw("suspend", "offers", offer, "Снова"), 409, "INVALID_TRANSITION");
    assertProblem(moderateRaw("restore", "offers", offer, "Вернуть"), 409, "INVALID_TRANSITION");
    assertThat(moderate("archive", "offers", offer, "Повтор", 200).path("changes")).isEmpty();
  }

  @Test
  void closingPlaceArchivesEveryOfferAndNotifiesEachSubmission() throws Exception {
    var first = published(newPlace(1));
    Place existing = catalog.place(first.placeId()).orElseThrow();
    var second =
        published(
            command(
                ReviewedSubmission.Type.NEW_OFFER,
                existing.data(),
                List.of(offer("Вторая акция"))));
    assertThat(second.placeId()).isEqualTo(first.placeId());

    var result = moderate("archive", "places", first.placeId(), "Место закрыто навсегда", 200);
    assertThat(result.path("changes")).hasSize(2);
    assertThat(
            jdbc.getJdbcTemplate()
                .queryForObject(
                    "SELECT count(*) FROM offers WHERE status='ARCHIVED'", Integer.class))
        .isEqualTo(2);
    var archived = workflowEvents("SubmissionArchived");
    assertThat(archived).hasSize(2);
    assertThat(archived.stream().map(e -> e.path("data").path("submissionId").asString()))
        .containsExactlyInAnyOrder(
            first.command().submissionId().toString(), second.command().submissionId().toString());
    assertThat(moderate("archive", "places", first.placeId(), "Повтор", 200).path("changes"))
        .isEmpty();
  }

  @Test
  void reapprovalAfterReopenReinstatesOffersAndConfirmsPublicationAgain() throws Exception {
    var publication = published(newPlace(1));
    var command = publication.command();
    UUID offer = publication.offers().getFirst();
    moderate("suspend", "offers", offer, "Нужна повторная проверка", 200);
    receive(statusEvent(command, 4, "PUBLISHED", "SUSPENDED", 6));
    receive(statusEvent(command, 5, "SUSPENDED", "PENDING_REVIEW", 7));
    receive(statusEvent(command, 6, "PENDING_REVIEW", "IN_REVIEW", 8));
    receive(statusEvent(command, 7, "IN_REVIEW", "APPROVED", 9));

    assertThat(worker.publishBatch(10)).isEqualTo(1);
    assertThat(catalog.offer(offer).orElseThrow().status()).isEqualTo(OfferStatus.ACTIVE);
    assertThat(
            call("GET", "/api/v1/catalog/places/" + publication.placeId(), null, null).statusCode())
        .isEqualTo(200);
    var published = workflowEvents("OfferPublished");
    assertThat(published).hasSize(2);
    assertThat(published.getLast().path("data").path("expectedRowVersion").asInt()).isEqualTo(9);
    assertThat(published.getLast().path("data").path("offerIds").get(0).asString())
        .isEqualTo(offer.toString());
    assertThat(count("places")).isEqualTo(1);
    assertThat(count("offers")).isEqualTo(1);
    var reinstated =
        jdbc.queryForMap(
            "SELECT actor_id,reason FROM catalog_lifecycle_actions WHERE action='REINSTATE'",
            Map.of());
    assertThat(reinstated.get("actor_id")).isNull();

    receive(statusEvent(command, 8, "APPROVED", "PUBLISHED", 10));
    assertThat(worker.publishBatch(10)).isZero();
    assertThat(workflowEvents("SubmissionSuspended")).hasSize(1);
    assertThat(workflowEvents("SubmissionArchived")).isEmpty();
  }

  @Test
  void correctedVersionAfterReopenReplacesEarlierOffersOnSamePlace() throws Exception {
    var publication = published(newPlace(2));
    var first = publication.command();
    for (UUID offer : publication.offers())
      moderate("suspend", "offers", offer, "Адрес и условия устарели", 200);
    reopenUntilChangesRequested(first);
    var second =
        correction(
            first,
            new CardSnapshot(
                movedPlace(), List.of(offer("Скидка 20% по студенческому")), List.of()),
            null);
    receive(versionEvent(second, "SubmissionSubmitted", 8));
    receive(metadataEvent(second));
    receive(statusEvent(second, 9, "IN_REVIEW", "APPROVED", 12));
    int searchEventsBefore = outbox("catalog.search.events").size();

    assertThat(worker.publishBatch(10)).isEqualTo(1);
    assertThat(publicationOutcome()).isEqualTo("PUBLISHED");
    assertThat(count("places")).isEqualTo(1);
    assertThat(catalog.place(publication.placeId()).orElseThrow().addressLine())
        .isEqualTo("Кронверкский пр., 51");
    for (UUID earlier : publication.offers())
      assertThat(catalog.offer(earlier).orElseThrow().status()).isEqualTo(OfferStatus.ARCHIVED);
    List<UUID> current = publishedOffers(second);
    assertThat(current).hasSize(1).doesNotContainAnyElementsOf(publication.offers());
    Offer fresh = catalog.offer(current.getFirst()).orElseThrow();
    assertThat(fresh.status()).isEqualTo(OfferStatus.ACTIVE);
    assertThat(fresh.placeId()).isEqualTo(publication.placeId());
    assertThat(fresh.approvedVersionId()).isEqualTo(second.versionId());

    var published = workflowEvents("OfferPublished");
    assertThat(published).hasSize(2);
    var data = published.getLast().path("data");
    assertThat(data.path("versionId").asString()).isEqualTo(second.versionId().toString());
    assertThat(data.path("versionNo").asInt()).isEqualTo(2);
    assertThat(data.path("expectedRowVersion").asInt()).isEqualTo(12);
    assertThat(data.path("offerIds")).hasSize(1);
    assertThat(data.path("offerIds").get(0).asString()).isEqualTo(fresh.id().toString());

    var replaced =
        jdbc.queryForList(
            "SELECT actor_id,reason,from_status::text AS from_status FROM catalog_lifecycle_actions"
                + " WHERE action='REPLACE'",
            Map.of());
    assertThat(replaced).hasSize(2);
    for (var row : replaced) {
      assertThat(row.get("actor_id")).isNull();
      assertThat(row.get("reason")).isEqualTo("SUBMISSION_VERSION_REPLACED");
      assertThat(row.get("from_status")).isEqualTo("SUSPENDED");
    }
    var search = outbox("catalog.search.events");
    assertThat(search).hasSize(searchEventsBefore + 1);
    assertThat(search.getLast().path("data").path("place").path("addressLine").asString())
        .isEqualTo("Кронверкский пр., 51");
    assertThat(search.getLast().path("data").path("offers")).hasSize(3);
    var card = body(call("GET", "/api/v1/catalog/places/" + publication.placeId(), null, null));
    assertThat(card.path("offers")).hasSize(1);
    assertThat(card.path("offers").get(0).path("id").asString()).isEqualTo(fresh.id().toString());

    receive(statusEvent(second, 10, "APPROVED", "PUBLISHED", 13));
    assertThat(workflowEvents("SubmissionSuspended")).hasSize(1);
    assertThat(workflowEvents("SubmissionArchived")).isEmpty();
  }

  @Test
  void correctionKeepsNewerPlaceDataUnlessAuthorAlsoChangedPlace() throws Exception {
    var untouched = published(newPlace(1));
    moderate("suspend", "offers", untouched.offers().getFirst(), "Проверяем", 200);
    reopenUntilChangesRequested(untouched.command());
    renamePlaceByAnotherSubmission(untouched.placeId(), "Зерно на Кронверкском");
    var sameAddress =
        correction(
            untouched.command(),
            new CardSnapshot(place(), List.of(offer("Новые условия")), List.of()),
            null);
    receive(versionEvent(sameAddress, "SubmissionSubmitted", 8));
    receive(metadataEvent(sameAddress));
    receive(statusEvent(sameAddress, 9, "IN_REVIEW", "APPROVED", 12));
    assertThat(worker.publishBatch(10)).isEqualTo(1);
    assertThat(publicationOutcome(untouched.command())).isEqualTo("PUBLISHED");
    assertThat(catalog.place(untouched.placeId()).orElseThrow().name())
        .isEqualTo("Зерно на Кронверкском");

    var moved = published(newPlace(1));
    moderate("suspend", "offers", moved.offers().getFirst(), "Проверяем", 200);
    reopenUntilChangesRequested(moved.command());
    renamePlaceByAnotherSubmission(moved.placeId(), "Зерно, новая вывеска");
    var newAddress =
        correction(
            moved.command(),
            new CardSnapshot(movedPlace(), List.of(offer("Новые условия")), List.of()),
            null);
    receive(versionEvent(newAddress, "SubmissionSubmitted", 8));
    receive(metadataEvent(newAddress));
    receive(statusEvent(newAddress, 9, "IN_REVIEW", "APPROVED", 12));
    assertThat(worker.publishBatch(10)).isEqualTo(1);
    var state =
        jdbc.queryForMap(
            "SELECT publication_outcome,publication_error FROM catalog_submission_state"
                + " WHERE submission_id=:id",
            Map.of("id", moved.command().submissionId()));
    assertThat(state.get("publication_outcome")).isEqualTo("BLOCKED");
    assertThat(state.get("publication_error")).isEqualTo("PLACE_VERSION_CONFLICT");
    Place kept = catalog.place(moved.placeId()).orElseThrow();
    assertThat(kept.name()).isEqualTo("Зерно, новая вывеска");
    assertThat(kept.addressLine()).isEqualTo("Кронверкский пр., 49");
    assertThat(catalog.offer(moved.offers().getFirst()).orElseThrow().status())
        .isEqualTo(OfferStatus.SUSPENDED);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM catalog_publications WHERE version_id=:version",
                Map.of("version", newAddress.versionId()),
                Integer.class))
        .isZero();
  }

  @Test
  void correctedChangeAfterReopenReturnsSuspendedOfferWithNewConditions() throws Exception {
    var original = published(newPlace(1));
    UUID offerId = original.offers().getFirst();
    var change = published(change(offerId, "Скидка 20%", LocalDate.of(2026, 12, 31)));
    moderate("suspend", "offers", offerId, "Условия изменились", 200);
    var suspended = workflowEvents("SubmissionSuspended");
    assertThat(suspended).hasSize(1);
    assertThat(suspended.getFirst().path("data").path("submissionId").asString())
        .isEqualTo(change.command().submissionId().toString());

    var first = change.command();
    receive(statusEvent(first, 4, "PUBLISHED", "SUSPENDED", 6));
    receive(statusEvent(first, 5, "SUSPENDED", "PENDING_REVIEW", 7));
    receive(statusEvent(first, 6, "PENDING_REVIEW", "IN_REVIEW", 8));
    Offer hidden = catalog.offer(offerId).orElseThrow();
    Place place = catalog.place(hidden.placeId()).orElseThrow();
    var corrected =
        correction(
            first,
            new CardSnapshot(
                place.data(),
                List.of(offerData(offerId, "Скидка 25% по будням", LocalDate.of(2027, 1, 31))),
                List.of()),
            hidden.rowVersion());
    receive(versionEvent(corrected, "SubmissionVersionCreated", 7));
    receive(metadataEvent(corrected));
    receive(statusEvent(corrected, 8, "IN_REVIEW", "APPROVED", 12));

    assertThat(worker.publishBatch(10)).isEqualTo(1);
    assertThat(publicationOutcome(first)).isEqualTo("PUBLISHED");
    Offer returned = catalog.offer(offerId).orElseThrow();
    assertThat(returned.status()).isEqualTo(OfferStatus.ACTIVE);
    assertThat(returned.data().conditions()).isEqualTo("Скидка 25% по будням");
    assertThat(returned.approvedVersionId()).isEqualTo(corrected.versionId());
    assertThat(workflowEvents("OfferPublicationConflicted")).isEmpty();
    var data = workflowEvents("OfferPublished").getLast().path("data");
    assertThat(data.path("versionId").asString()).isEqualTo(corrected.versionId().toString());
    assertThat(data.path("offerIds").get(0).asString()).isEqualTo(offerId.toString());
    var reinstated =
        jdbc.queryForMap(
            "SELECT actor_id,reason,from_status::text AS from_status,to_status::text AS to_status"
                + " FROM catalog_lifecycle_actions WHERE action='REINSTATE'",
            Map.of());
    assertThat(reinstated.get("actor_id")).isNull();
    assertThat(reinstated.get("from_status")).isEqualTo("SUSPENDED");
    assertThat(reinstated.get("to_status")).isEqualTo("ACTIVE");
    assertThat(body(call("GET", "/api/v1/catalog/places/" + place.id(), null, null)).path("offers"))
        .hasSize(1);
  }

  @Test
  void changeRenewsExpiredOfferButNotOfferSuspendedForAnotherSubmission() throws Exception {
    var original = published(newPlace(2));
    UUID expired = original.offers().get(0);
    UUID hidden = original.offers().get(1);
    jdbc.update(
        "UPDATE offers SET status='EXPIRED',row_version=row_version+1 WHERE id=:id",
        Map.of("id", expired));

    published(change(expired, "Продлили до конца января", LocalDate.of(2027, 1, 31)));
    Offer renewed = catalog.offer(expired).orElseThrow();
    assertThat(renewed.status()).isEqualTo(OfferStatus.ACTIVE);
    assertThat(renewed.data().validUntil()).isEqualTo(LocalDate.of(2027, 1, 31));
    assertThat(count("catalog_lifecycle_actions")).isZero();

    moderate("suspend", "offers", hidden, "Жалоба на условия", 200);
    var foreign = change(hidden, "Другая формулировка", LocalDate.of(2026, 12, 31));
    receive(versionEvent(foreign, "SubmissionSubmitted", 1));
    receive(metadataEvent(foreign));
    receive(statusEvent(foreign, 2, "IN_REVIEW", "APPROVED", 4));
    assertThat(worker.publishBatch(10)).isEqualTo(1);
    assertThat(catalog.offer(hidden).orElseThrow().status()).isEqualTo(OfferStatus.SUSPENDED);
    var conflicts = workflowEvents("OfferPublicationConflicted");
    assertThat(conflicts).hasSize(1);
    assertThat(conflicts.getFirst().path("data").path("submissionId").asString())
        .isEqualTo(foreign.submissionId().toString());
  }

  @Test
  void reapprovalAfterEveryOfferWasArchivedConfirmsThenArchivesSubmission() throws Exception {
    var publication = published(newPlace(1));
    var command = publication.command();
    UUID offer = publication.offers().getFirst();
    moderate("suspend", "offers", offer, "Проверяем", 200);
    receive(statusEvent(command, 4, "PUBLISHED", "SUSPENDED", 6));
    receive(statusEvent(command, 5, "SUSPENDED", "PENDING_REVIEW", 7));
    moderate("archive", "offers", offer, "Заведение закрылось во время проверки", 200);
    assertThat(workflowEvents("SubmissionArchived")).isEmpty();
    receive(statusEvent(command, 6, "PENDING_REVIEW", "IN_REVIEW", 8));
    receive(statusEvent(command, 7, "IN_REVIEW", "APPROVED", 9));

    assertThat(worker.publishBatch(10)).isEqualTo(1);
    assertThat(catalog.offer(offer).orElseThrow().status()).isEqualTo(OfferStatus.ARCHIVED);
    assertThat(workflowEvents("OfferPublished")).hasSize(2);
    receive(statusEvent(command, 8, "APPROVED", "PUBLISHED", 10));
    var archived = workflowEvents("SubmissionArchived");
    assertThat(archived).hasSize(1);
    assertThat(archived.getFirst().path("data").path("expectedRowVersion").asInt()).isEqualTo(10);
    assertThat(archived.getFirst().path("data").path("reason").asString())
        .isEqualTo("Заведение закрылось во время проверки");
  }

  @Test
  void moderatorCommandWaitsForPublicationWorkerInsteadOfDeadlocking() throws Exception {
    var publication = published(newPlace(1));
    UUID offer = publication.offers().getFirst();
    UUID submission = publication.command().submissionId();
    var submissionLocked = new CountDownLatch(1);
    var executor = Executors.newSingleThreadExecutor();
    try {
      Future<?> workerTransaction =
          executor.submit(() ->
              tx.executeWithoutResult(status -> {
                jdbc.queryForList(
                    "SELECT submission_id FROM catalog_submission_state"
                        + " WHERE submission_id=:id FOR UPDATE",
                    Map.of("id", submission));
                submissionLocked.countDown();
                awaitBlockedBackend();
                catalog.lockPlace(publication.placeId()).orElseThrow();
                catalog.lockOffer(offer).orElseThrow();
              }));
      assertThat(submissionLocked.await(30, TimeUnit.SECONDS)).isTrue();
      var moderator =
          CompletableFuture.supplyAsync(() -> {
            try {
              return moderateRaw("suspend", "offers", offer, "Жалоба во время публикации");
            } catch (Exception failure) {
              throw new IllegalStateException(failure);
            }
          });
      workerTransaction.get(60, TimeUnit.SECONDS);
      var response = moderator.get(60, TimeUnit.SECONDS);
      assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
      assertThat(catalog.offer(offer).orElseThrow().status()).isEqualTo(OfferStatus.SUSPENDED);
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  void publicResponsesStayCacheableAndRejectedUrlsUseProblemJson() throws Exception {
    var publication = published(newPlace(1));
    var card = call("GET", "/api/v1/catalog/places/" + publication.placeId(), null, null);
    assertThat(card.statusCode()).isEqualTo(200);
    assertThat(card.headers().firstValue("Cache-Control")).isEmpty();
    assertThat(card.headers().firstValue("Pragma")).isEmpty();
    assertThat(card.headers().firstValue("X-Content-Type-Options")).contains("nosniff");
    var moderation =
        call(
            "GET",
            "/api/v1/catalog/moderation/offers/" + publication.offers().getFirst(),
            token(claims("MODERATOR")),
            null);
    assertThat(moderation.headers().firstValue("Cache-Control").orElse("")).contains("no-store");
    assertProblem(
        call("GET", "/api/v1/catalog/places/" + publication.placeId() + ";x=1", null, null),
        400,
        "MALFORMED_REQUEST");
  }

  @Test
  void moderatorViewShowsHiddenOffersPublicationAndHistory() throws Exception {
    var publication = published(newPlace(2));
    UUID offer = publication.offers().getFirst();
    moderate("suspend", "offers", offer, "Проверяем условия", 200);

    var view =
        body(
            call(
                "GET",
                "/api/v1/catalog/moderation/offers/" + offer,
                token(claims("MODERATOR")),
                null));
    assertThat(view.path("status").asString()).isEqualTo("SUSPENDED");
    assertThat(view.path("publication").path("submissionId").asString())
        .isEqualTo(publication.command().submissionId().toString());
    assertThat(view.path("knownSubmissionStatus").asString()).isEqualTo("PUBLISHED");
    assertThat(view.path("history")).hasSize(1);
    assertThat(view.path("history").get(0).path("actorId").asString())
        .isEqualTo(MODERATOR.toString());
    assertThat(view.path("history").get(0).path("reason").asString())
        .isEqualTo("Проверяем условия");

    var place =
        body(
            call(
                "GET",
                "/api/v1/catalog/moderation/places/" + publication.placeId(),
                token(claims("MODERATOR")),
                null));
    List<String> statuses = new ArrayList<>();
    for (JsonNode placeOffer : place.path("offers"))
      statuses.add(placeOffer.path("status").asString());
    assertThat(statuses).containsExactlyInAnyOrder("SUSPENDED", "ACTIVE");
  }

  @Test
  void commandsValidateReasonBodyAndTarget() throws Exception {
    UUID offer = published(newPlace(1)).offers().getFirst();
    assertProblem(moderateRaw("suspend", "offers", offer, "   "), 400, "INVALID_REASON");
    assertProblem(moderateRaw("suspend", "offers", offer, "x".repeat(2001)), 400, "INVALID_REASON");
    assertProblem(
        call(
            "POST",
            "/api/v1/catalog/moderation/offers/" + offer + "/suspend",
            token(claims("MODERATOR")),
            "{not json"),
        400,
        "MALFORMED_REQUEST");
    assertProblem(
        moderateRaw("suspend", "offers", UUID.randomUUID(), "Нет такой"), 404, "NOT_FOUND");
    assertProblem(
        moderateRaw("archive", "places", UUID.randomUUID(), "Нет такого"), 404, "NOT_FOUND");
    assertThat(catalog.offer(offer).orElseThrow().status()).isEqualTo(OfferStatus.ACTIVE);
    assertThat(count("catalog_lifecycle_actions")).isZero();
  }

  @Test
  void lifecycleAuditIsAppendOnly() throws Exception {
    UUID offer = published(newPlace(1)).offers().getFirst();
    moderate("suspend", "offers", offer, "Проверка", 200);
    assertThatThrownBy(
            () -> jdbc.getJdbcTemplate().update("UPDATE catalog_lifecycle_actions SET reason='x'"))
        .isInstanceOf(DataAccessException.class);
    assertThatThrownBy(() -> jdbc.getJdbcTemplate().update("DELETE FROM catalog_lifecycle_actions"))
        .isInstanceOf(DataAccessException.class);
    assertThat(count("catalog_lifecycle_actions")).isEqualTo(1);
  }

  record Published(ReviewedSubmission command, UUID placeId, List<UUID> offers) {}

  Published published(ReviewedSubmission command) {
    receive(versionEvent(command, "SubmissionSubmitted", 1));
    receive(metadataEvent(command));
    receive(statusEvent(command, 2, "IN_REVIEW", "APPROVED", 4));
    assertThat(worker.publishBatch(10)).isEqualTo(1);
    receive(statusEvent(command, 3, "APPROVED", "PUBLISHED", 5));
    List<UUID> offers = publishedOffers(command);
    UUID placeId = catalog.offer(offers.getFirst()).orElseThrow().placeId();
    return new Published(command, placeId, offers);
  }

  List<UUID> publishedOffers(ReviewedSubmission command) {
    return jdbc.queryForObject(
        "SELECT offer_ids FROM catalog_publications WHERE version_id=:version",
        Map.of("version", command.versionId()),
        (rs, n) -> {
          List<UUID> ids = new ArrayList<>();
          for (Object id : (Object[]) rs.getArray(1).getArray())
            ids.add(UUID.fromString(id.toString()));
          return ids;
        });
  }

  void reopenUntilChangesRequested(ReviewedSubmission command) {
    receive(statusEvent(command, 4, "PUBLISHED", "SUSPENDED", 6));
    receive(statusEvent(command, 5, "SUSPENDED", "PENDING_REVIEW", 7));
    receive(statusEvent(command, 6, "PENDING_REVIEW", "IN_REVIEW", 8));
    receive(statusEvent(command, 7, "IN_REVIEW", "CHANGES_REQUESTED", 9));
  }

  ReviewedSubmission correction(
      ReviewedSubmission first, CardSnapshot payload, Integer baseOfferRowVersion) {
    return new ReviewedSubmission(
        first.submissionId(),
        UUID.randomUUID(),
        first.versionNo() + 1,
        12,
        first.type(),
        payload,
        first.resolvedTimezone(),
        baseOfferRowVersion,
        first.basePlaceRowVersion(),
        first.correlationId());
  }

  ReviewedSubmission change(UUID offerId, String conditions, LocalDate validUntil) {
    Offer current = catalog.offer(offerId).orElseThrow();
    Place place = catalog.place(current.placeId()).orElseThrow();
    return new ReviewedSubmission(
        UUID.randomUUID(),
        UUID.randomUUID(),
        1,
        4,
        ReviewedSubmission.Type.CHANGE,
        new CardSnapshot(
            place.data(), List.of(offerData(offerId, conditions, validUntil)), List.of()),
        "Europe/Moscow",
        current.rowVersion(),
        null,
        "submission-flow-1");
  }

  OfferData offerData(UUID id, String conditions, LocalDate validUntil) {
    return new OfferData(
        id,
        conditions,
        DiscountType.PERCENT,
        new BigDecimal("15"),
        new Source(SourceType.WEBSITE, "https://example.com/students", null),
        LocalDate.of(2026, 11, 1),
        validUntil,
        List.of());
  }

  PlaceData movedPlace() {
    return new PlaceData(
        null,
        "Кофейня «Зерно»",
        "Санкт-Петербург",
        "Кронверкский пр., 51",
        new Location(59.9573, 30.3090),
        "cafe");
  }

  void renamePlaceByAnotherSubmission(UUID placeId, String name) {
    Place current = catalog.place(placeId).orElseThrow();
    PlaceData data = current.data();
    catalog.updatePlace(
        new PlaceData(
            placeId, name, data.city(), data.addressLine(), data.location(), data.categoryCode()),
        current.timezone(),
        current.rowVersion(),
        Instant.parse("2026-11-06T10:00:00Z"));
  }

  String publicationOutcome() {
    return jdbc.queryForObject(
        "SELECT publication_outcome FROM catalog_submission_state", Map.of(), String.class);
  }

  String publicationOutcome(ReviewedSubmission command) {
    return jdbc.queryForObject(
        "SELECT publication_outcome FROM catalog_submission_state WHERE submission_id=:id",
        Map.of("id", command.submissionId()),
        String.class);
  }

  void awaitBlockedBackend() {
    for (int attempt = 0; attempt < 200; attempt++) {
      Integer waiting =
          jdbc.getJdbcTemplate()
              .queryForObject(
                  "SELECT count(*) FROM pg_stat_activity WHERE wait_event_type='Lock'",
                  Integer.class);
      if (waiting != null && waiting > 0) return;
      try {
        Thread.sleep(50);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(interrupted);
      }
    }
    throw new IllegalStateException("moderator request never waited for a lock");
  }

  ReviewedSubmission newPlace(int offers) {
    return command(
        ReviewedSubmission.Type.NEW_PLACE,
        place(),
        java.util.stream.IntStream.range(0, offers).mapToObj(i -> offer("Скидка " + i)).toList());
  }

  ReviewedSubmission command(
      ReviewedSubmission.Type type, PlaceData place, List<OfferData> offers) {
    return new ReviewedSubmission(
        UUID.randomUUID(),
        UUID.randomUUID(),
        1,
        4,
        type,
        new CardSnapshot(place, offers, List.of()),
        "Europe/Moscow",
        null,
        null,
        "submission-flow-1");
  }

  PlaceData place() {
    return new PlaceData(
        null,
        "Кофейня «Зерно»",
        "Санкт-Петербург",
        "Кронверкский пр., 49",
        new Location(59.9571, 30.3083),
        "cafe");
  }

  OfferData offer(String conditions) {
    return new OfferData(
        null,
        conditions,
        DiscountType.PERCENT,
        new BigDecimal("15"),
        new Source(SourceType.WEBSITE, "https://example.com/students", null),
        LocalDate.of(2026, 11, 1),
        LocalDate.of(2026, 12, 31),
        List.of());
  }

  ObjectNode envelope(ReviewedSubmission command, String type) {
    var event =
        json.createObjectNode()
            .put("eventId", UUID.randomUUID().toString())
            .put("eventType", type)
            .put("producer", "submission")
            .put("schemaVersion", 1)
            .put("occurredAt", "2026-11-06T10:00:00Z")
            .put("correlationId", command.correlationId());
    event
        .putObject("data")
        .put("submissionId", command.submissionId().toString())
        .put("versionId", command.versionId().toString())
        .put("versionNo", command.versionNo());
    return event;
  }

  ObjectNode versionEvent(ReviewedSubmission command, String type, long sequence) {
    var event = envelope(command, type).put("aggregateSequence", sequence);
    var data = (ObjectNode) event.path("data");
    JsonNode payload = json.valueToTree(command.payload());
    data.set("payload", payload);
    data.put("payloadSchemaVersion", 1)
        .put("contentSha256", SubmissionPayloadHash.hash(payload))
        .put("authorId", UUID.randomUUID().toString())
        .put("rowVersion", 1);
    data.set("baseOfferRowVersion", json.valueToTree(command.baseOfferRowVersion()));
    return event;
  }

  ObjectNode metadataEvent(ReviewedSubmission command) {
    var event = envelope(command, "SubmissionPublicationMetadata");
    var data = (ObjectNode) event.path("data");
    data.put("type", command.type().name()).put("resolvedTimezone", command.resolvedTimezone());
    data.set("basePlaceRowVersion", json.valueToTree(command.basePlaceRowVersion()));
    return event;
  }

  ObjectNode statusEvent(
      ReviewedSubmission command, long sequence, String from, String to, int rowVersion) {
    var event = envelope(command, "SubmissionStatusChanged").put("aggregateSequence", sequence);
    ((ObjectNode) event.path("data"))
        .put("fromStatus", from)
        .put("toStatus", to)
        .put("rowVersion", rowVersion);
    return event;
  }

  void receive(JsonNode event) {
    String topic =
        event.path("eventType").asString().equals("SubmissionPublicationMetadata")
            ? SubmissionInbox.METADATA
            : SubmissionInbox.EVENTS;
    inbox.accept(topic, event.path("data").path("submissionId").asString(), event.toString());
  }

  List<JsonNode> outbox(String topic) {
    return jdbc.query(
        "SELECT payload::text FROM catalog_outbox WHERE topic=:topic ORDER BY delivery_sequence",
        Map.of("topic", topic),
        (rs, n) -> json.readTree(rs.getString(1)));
  }

  List<JsonNode> workflowEvents(String type) {
    return outbox("submission.workflow.v1").stream()
        .filter(event -> event.path("eventType").asString().equals(type))
        .toList();
  }

  int count(String table) {
    return jdbc.getJdbcTemplate().queryForObject("SELECT count(*) FROM " + table, Integer.class);
  }

  JsonNode moderate(String action, String resource, UUID id, String reason, int status)
      throws Exception {
    var response = moderateRaw(action, resource, id, reason);
    assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
    return body(response);
  }

  HttpResponse<String> moderateRaw(String action, String resource, UUID id, String reason)
      throws Exception {
    return call(
        "POST",
        "/api/v1/catalog/moderation/" + resource + "/" + id + "/" + action,
        token(claims("MODERATOR")),
        json.writeValueAsString(Map.of("reason", reason)));
  }

  HttpResponse<String> call(String method, String path, String bearer, String body)
      throws Exception {
    var request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("X-Correlation-ID", "moderator-request-1")
            .method(
                method,
                body == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body));
    if (body != null) request.header("Content-Type", "application/json");
    if (bearer != null) request.header("Authorization", "Bearer " + bearer);
    try (var http = HttpClient.newHttpClient()) {
      return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
  }

  JsonNode body(HttpResponse<String> response) {
    return response.body().isBlank() ? json.createObjectNode() : json.readTree(response.body());
  }

  void assertProblem(HttpResponse<String> response, int status, String code) {
    assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
    assertThat(response.headers().firstValue("Content-Type").orElse(""))
        .startsWith("application/problem+json");
    JsonNode problem = body(response);
    assertThat(problem.path("status").asInt()).isEqualTo(status);
    assertThat(problem.path("code").asString()).isEqualTo(code);
    assertThat(problem.path("correlationId").asString()).isEqualTo("moderator-request-1");
  }

  static List<String> propertyNames(JsonNode node) {
    return node.properties().stream().map(Map.Entry::getKey).toList();
  }

  JWTClaimsSet.Builder claims(String... roles) {
    Instant now = Instant.now();
    return new JWTClaimsSet.Builder()
        .issuer(ISSUER)
        .audience("student-discounts-api")
        .subject(MODERATOR.toString())
        .claim("sid", UUID.randomUUID().toString())
        .issueTime(Date.from(now))
        .expirationTime(Date.from(now.plusSeconds(300)))
        .claim("roles", List.of(roles));
  }

  String token(JWTClaimsSet.Builder claims) throws Exception {
    return sign(SIGNING_KEY, claims.build());
  }

  static String sign(RSAKey key, JWTClaimsSet claims) throws Exception {
    var jwt =
        new SignedJWT(
            new JWSHeader.Builder(JWSAlgorithm.RS256)
                .keyID(key.getKeyID())
                .type(JOSEObjectType.JWT)
                .build(),
            claims);
    jwt.sign(new RSASSASigner(key));
    return jwt.serialize();
  }

  static RSAKey rsaKey(String keyId) {
    try {
      return new RSAKeyGenerator(2048).keyID(keyId).generate();
    } catch (Exception failure) {
      throw new IllegalStateException(failure);
    }
  }

  static HttpServer jwksServer() {
    try {
      HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      byte[] keys =
          new JWKSet(SIGNING_KEY.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
      server.createContext(
          "/.well-known/jwks.json",
          exchange -> {
            if (!AUTH_AVAILABLE.get()) {
              exchange.sendResponseHeaders(503, -1);
              exchange.close();
              return;
            }
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, keys.length);
            exchange.getResponseBody().write(keys);
            exchange.close();
          });
      server.start();
      return server;
    } catch (Exception failure) {
      throw new IllegalStateException(failure);
    }
  }
}
