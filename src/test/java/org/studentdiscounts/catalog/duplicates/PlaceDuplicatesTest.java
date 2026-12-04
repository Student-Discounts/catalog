package org.studentdiscounts.catalog.duplicates;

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
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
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
import org.studentdiscounts.catalog.persistence.CatalogRepository;
import org.studentdiscounts.catalog.publication.CatalogPublicationService;
import org.studentdiscounts.catalog.publication.ReviewedSubmission;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"catalog.expiration.enabled=false", "catalog.bootstrap.enabled=false"})
class PlaceDuplicatesTest {
  static final String ISSUER = "http://auth.test";
  static final double LAT = 59.9571;
  static final double LON = 30.3083;
  static final RSAKey SIGNING_KEY = rsaKey();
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
  @Autowired CatalogPublicationService publications;
  @Autowired NamedParameterJdbcTemplate jdbc;
  @Autowired ObjectMapper json;
  @LocalServerPort int port;

  UUID exact;
  UUID sameBuilding;
  UUID branch;
  UUID misplacedPin;
  UUID hidden;

  @BeforeEach
  void seed() {
    jdbc.getJdbcTemplate()
        .execute(
            "TRUNCATE"
                + " catalog_submission_notices,catalog_lifecycle_actions,catalog_inbox_quarantine,"
                + "catalog_submission_inbox,catalog_submission_state,catalog_submission_versions,"
                + "catalog_submission_metadata,catalog_outbox,catalog_offer_snapshots,catalog_publications,offer_schedule,offers,places,categories"
                + " CASCADE");
    catalog.saveCategory(new Category("cafe", "Кафе", 1, true));
    exact =
        place(
            "Кофейня «Зерно»",
            "Кронверкский пр., 49",
            LAT,
            LON,
            "Скидка 15% по студенческому билету");
    sameBuilding =
        place("Пышечная", "Кронверкский пр., 47", LAT + 0.00018, LON, "Пышка в подарок к кофе");
    branch = place("Зерно", "Большой пр. П.С., 10", LAT + 0.0072, LON, "Скидка 10% студентам");
    misplacedPin =
        place("Зерно у ИТМО", "пр-т Кронверкский, д. 49", LAT + 0.0135, LON, "Десерт в подарок");
    place("Зерно", "Невский пр., 28", LAT + 0.045, LON, "Скидка 15% по студенческому билету");
    place("Кофейня «Бобы»", "Кронверкский пр., 61", LAT, LON + 0.00897, "Скидка 20%");
    hidden =
        place(
            "Зерно",
            "Кронверкский проспект, дом 49",
            LAT,
            LON + 0.00018,
            "Скидка 15% по студенческому");
    jdbc.update(
        "UPDATE offers SET status='SUSPENDED' WHERE place_id=:place", Map.of("place", hidden));
  }

  @Test
  void publicSearchRanksSameAddressThenSimilarNameThenDistanceAmongVisiblePlaces()
      throws Exception {
    var response =
        get(
            "/api/v1/catalog/places/duplicates",
            query(
                "lat", LAT,
                "lon", LON,
                "name", "Зерно",
                "addressLine", "Кронверкский проспект, д. 49",
                "conditions", "Скидка 15% студентам по студенческому билету"),
            null);
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    var candidates = json.readTree(response.body()).path("candidates");
    assertThat(ids(candidates))
        .containsExactly(
            exact.toString(), misplacedPin.toString(), branch.toString(), sameBuilding.toString());

    var first = candidates.get(0);
    assertThat(reasons(first))
        .containsExactly("SAME_ADDRESS", "NEARBY", "SIMILAR_NAME", "SIMILAR_OFFER");
    assertThat(first.path("distanceMeters").asInt()).isZero();
    assertThat(first.path("nameSimilarity").asDouble()).isEqualTo(1.0);
    assertThat(first.path("name").asString()).isEqualTo("Кофейня «Зерно»");
    assertThat(first.path("location").path("lat").asDouble()).isCloseTo(LAT, within(1e-9));
    assertThat(first.path("offers")).hasSize(1);
    assertThat(first.path("offers").get(0).path("status").asString()).isEqualTo("ACTIVE");
    assertThat(first.path("offers").get(0).path("conditionsSimilarity").asDouble())
        .isGreaterThanOrEqualTo(0.5);

    assertThat(reasons(candidates.get(1))).containsExactly("SAME_ADDRESS");
    assertThat(candidates.get(1).path("distanceMeters").asInt()).isBetween(1490, 1520);
    assertThat(reasons(candidates.get(2))).containsExactly("SIMILAR_NAME");
    assertThat(candidates.get(2).path("distanceMeters").asInt()).isBetween(790, 815);
    assertThat(reasons(candidates.get(3))).containsExactly("NEARBY");
    assertThat(candidates.get(3).path("distanceMeters").asInt()).isBetween(18, 22);
    assertThat(candidates.get(3).path("nameSimilarity").asDouble()).isZero();
    assertThat(response.body()).doesNotContain("source", "note", "approvedVersion");
  }

  @Test
  void withoutNameAndAddressOnlyNearbyPlacesAreCandidates() throws Exception {
    var candidates =
        json.readTree(
                get("/api/v1/catalog/places/duplicates", query("lat", LAT, "lon", LON), null)
                    .body())
            .path("candidates");
    assertThat(ids(candidates)).containsExactly(exact.toString(), sameBuilding.toString());
    assertThat(candidates.get(0).path("nameSimilarity").isNull()).isTrue();
    assertThat(candidates.get(0).path("offers").get(0).path("conditionsSimilarity").isNull())
        .isTrue();

    var limited =
        json.readTree(
                get(
                        "/api/v1/catalog/places/duplicates",
                        query("lat", LAT, "lon", LON, "limit", 1),
                        null)
                    .body())
            .path("candidates");
    assertThat(ids(limited)).containsExactly(exact.toString());

    var empty =
        json.readTree(
                get(
                        "/api/v1/catalog/places/duplicates",
                        query("lat", 55.7558, "lon", 37.6173, "name", "Зерно"),
                        null)
                    .body())
            .path("candidates");
    assertThat(empty).isEmpty();
  }

  @Test
  void moderatorsAlsoSeeHiddenPlacesWithOfferStatuses() throws Exception {
    String path = "/api/v1/catalog/moderation/places/duplicates";
    String query =
        query("lat", LAT, "lon", LON, "name", "Зерно", "addressLine", "Кронверкский пр., 49");
    assertThat(get(path, query, null).statusCode()).isEqualTo(401);
    assertThat(get(path, query, token("STUDENT")).statusCode()).isEqualTo(403);

    var response = get(path, query, token("MODERATOR"));
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    var candidates = json.readTree(response.body()).path("candidates");
    assertThat(ids(candidates))
        .containsExactly(
            exact.toString(),
            hidden.toString(),
            misplacedPin.toString(),
            branch.toString(),
            sameBuilding.toString());
    assertThat(reasons(candidates.get(1)))
        .containsExactly("SAME_ADDRESS", "NEARBY", "SIMILAR_NAME");
    assertThat(candidates.get(1).path("offers").get(0).path("status").asString())
        .isEqualTo("SUSPENDED");
  }

  @Test
  void invalidQueriesAreRejectedAsProblems() throws Exception {
    String path = "/api/v1/catalog/places/duplicates";
    assertProblem(get(path, query("lon", LON), null), 400, "INVALID_QUERY");
    assertProblem(get(path, query("lat", 95, "lon", LON), null), 400, "INVALID_QUERY");
    assertProblem(get(path, query("lat", LAT, "lon", 181), null), 400, "INVALID_QUERY");
    assertProblem(get(path, query("lat", LAT, "lon", LON, "limit", 0), null), 400, "INVALID_QUERY");
    assertProblem(
        get(path, query("lat", LAT, "lon", LON, "limit", 21), null), 400, "INVALID_QUERY");
    assertProblem(
        get(path, query("lat", LAT, "lon", LON, "name", "я".repeat(201)), null),
        400,
        "INVALID_QUERY");
    assertProblem(get(path, query("lat", "north", "lon", LON), null), 400, "MALFORMED_REQUEST");
  }

  UUID place(String name, String address, double lat, double lon, String conditions) {
    var reviewed =
        new ReviewedSubmission(
            UUID.randomUUID(),
            UUID.randomUUID(),
            1,
            4,
            ReviewedSubmission.Type.NEW_PLACE,
            new CardSnapshot(
                new PlaceData(
                    null, name, "Санкт-Петербург", address, new Location(lat, lon), "cafe"),
                List.of(
                    new OfferData(
                        null,
                        conditions,
                        DiscountType.PERCENT,
                        new BigDecimal("15"),
                        new Source(SourceType.WEBSITE, "https://example.com/students", "note"),
                        LocalDate.of(2026, 11, 1),
                        LocalDate.of(2026, 12, 31),
                        List.of())),
                List.of()),
            "Europe/Moscow",
            null,
            null,
            "duplicates-test");
    return publications.publish(reviewed).placeId();
  }

  static String query(Object... pairs) {
    Map<String, Object> values = new LinkedHashMap<>();
    for (int i = 0; i < pairs.length; i += 2) values.put((String) pairs[i], pairs[i + 1]);
    return values.entrySet().stream()
        .map(entry ->
            entry.getKey()
                + "="
                + URLEncoder.encode(String.valueOf(entry.getValue()), StandardCharsets.UTF_8))
        .collect(Collectors.joining("&"));
  }

  static List<String> ids(JsonNode candidates) {
    return candidates.valueStream().map(node -> node.path("placeId").asString()).toList();
  }

  static List<String> reasons(JsonNode candidate) {
    return candidate.path("reasons").valueStream().map(JsonNode::asString).toList();
  }

  HttpResponse<String> get(String path, String query, String bearer) throws Exception {
    var request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path + "?" + query))
            .header("X-Correlation-ID", "duplicates-check-1")
            .GET();
    if (bearer != null) request.header("Authorization", "Bearer " + bearer);
    try (var http = HttpClient.newHttpClient()) {
      return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
  }

  void assertProblem(HttpResponse<String> response, int status, String code) {
    assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
    assertThat(response.headers().firstValue("Content-Type").orElse(""))
        .startsWith("application/problem+json");
    var problem = json.readTree(response.body());
    assertThat(problem.path("code").asString()).isEqualTo(code);
    assertThat(problem.path("correlationId").asString()).isEqualTo("duplicates-check-1");
  }

  static String token(String... roles) throws Exception {
    Instant now = Instant.now();
    var claims =
        new JWTClaimsSet.Builder()
            .issuer(ISSUER)
            .audience("student-discounts-api")
            .subject(UUID.randomUUID().toString())
            .claim("sid", UUID.randomUUID().toString())
            .issueTime(Date.from(now))
            .expirationTime(Date.from(now.plusSeconds(300)))
            .claim("roles", List.of(roles))
            .build();
    var jwt =
        new SignedJWT(
            new JWSHeader.Builder(JWSAlgorithm.RS256)
                .keyID(SIGNING_KEY.getKeyID())
                .type(JOSEObjectType.JWT)
                .build(),
            claims);
    jwt.sign(new RSASSASigner(SIGNING_KEY));
    return jwt.serialize();
  }

  static RSAKey rsaKey() {
    try {
      return new RSAKeyGenerator(2048).keyID("duplicates-test-key").generate();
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
