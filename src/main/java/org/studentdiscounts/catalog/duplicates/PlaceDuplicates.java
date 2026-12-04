package org.studentdiscounts.catalog.duplicates;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.studentdiscounts.catalog.model.DiscountType;
import org.studentdiscounts.catalog.model.Location;
import org.studentdiscounts.catalog.model.OfferStatus;

@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class PlaceDuplicates {
  static final int SEARCH_RADIUS_METERS = 2000;
  static final int NEAREST_PLACES = 500;
  static final int NEARBY_METERS = 50;
  static final int SIMILAR_NAME_METERS = 1000;
  static final double SIMILAR_NAME = 0.5;
  static final double SIMILAR_CONDITIONS = 0.5;
  private static final String PUBLIC_OFFER =
      """
      o.status='ACTIVE'
      AND (o.valid_from IS NULL OR o.valid_from<=(cast(:now as timestamptz) AT TIME ZONE p.timezone)::date)
      AND (o.valid_until IS NULL OR o.valid_until>=(cast(:now as timestamptz) AT TIME ZONE p.timezone)::date)
      """;
  private final NamedParameterJdbcTemplate jdbc;
  private final Clock clock;

  public PlaceDuplicates(NamedParameterJdbcTemplate jdbc, Clock clock) {
    this.jdbc = jdbc;
    this.clock = clock;
  }

  public enum Visibility {
    PUBLIC,
    MODERATION
  }

  public enum Reason {
    SAME_ADDRESS,
    NEARBY,
    SIMILAR_NAME,
    SIMILAR_OFFER
  }

  public record CandidateOffer(
      UUID id,
      OfferStatus status,
      String conditions,
      DiscountType discountType,
      BigDecimal discountValue,
      LocalDate validUntil,
      Double conditionsSimilarity) {}

  public record Candidate(
      UUID placeId,
      String name,
      String city,
      String addressLine,
      Location location,
      String categoryCode,
      int distanceMeters,
      Double nameSimilarity,
      List<Reason> reasons,
      List<CandidateOffer> offers) {}

  public record Candidates(List<Candidate> candidates) {}

  private record NearPlace(
      UUID id,
      String name,
      String city,
      String addressLine,
      String categoryCode,
      Location location,
      double distance) {}

  private record Match(
      NearPlace place, boolean sameAddress, Double nameSimilarity, List<Reason> reasons) {}

  public Candidates find(DuplicateQuery query, Visibility visibility) {
    var params =
        new MapSqlParameterSource()
            .addValue("lat", query.location().lat())
            .addValue("lon", query.location().lon())
            .addValue("radius", SEARCH_RADIUS_METERS)
            .addValue("nearest", NEAREST_PLACES)
            .addValue("now", Timestamp.from(clock.instant()));
    List<NearPlace> nearest =
        jdbc.query(
            """
            SELECT p.id,p.name,p.city,p.address_line,p.category_code,
              ST_Y(p.location::geometry) AS lat,ST_X(p.location::geometry) AS lon,
              ST_Distance(p.location,probe.point) AS distance
            FROM places p,(SELECT ST_SetSRID(ST_MakePoint(:lon,:lat),4326)::geography AS point) probe
            WHERE ST_DWithin(p.location,probe.point,:radius) %s
            ORDER BY p.location<->probe.point LIMIT :nearest
            """
                .formatted(
                    visibility == Visibility.PUBLIC
                        ? "AND EXISTS(SELECT 1 FROM offers o WHERE o.place_id=p.id AND "
                            + PUBLIC_OFFER
                            + ")"
                        : ""),
            params,
            (rs, n) ->
                new NearPlace(
                    rs.getObject("id", UUID.class),
                    rs.getString("name"),
                    rs.getString("city"),
                    rs.getString("address_line"),
                    rs.getString("category_code"),
                    new Location(rs.getDouble("lat"), rs.getDouble("lon")),
                    rs.getDouble("distance")));
    String addressKey = PlaceMatching.addressKey(query.addressLine());
    String nameKey = query.name() == null ? null : PlaceMatching.nameKey(query.name());
    List<Match> matches =
        nearest.stream()
            .map(place -> match(place, addressKey, nameKey))
            .filter(match -> !match.reasons().isEmpty())
            .sorted(
                Comparator.comparing(Match::sameAddress)
                    .reversed()
                    .thenComparing(
                        match -> match.nameSimilarity() == null ? 0.0 : match.nameSimilarity(),
                        Comparator.reverseOrder())
                    .thenComparingDouble(match -> match.place().distance()))
            .limit(query.limit())
            .toList();
    Map<UUID, List<CandidateOffer>> offers = offers(matches, query, visibility, params);
    return new Candidates(
        matches.stream()
            .map(match -> candidate(match, offers.getOrDefault(match.place().id(), List.of())))
            .toList());
  }

  private Match match(NearPlace place, String addressKey, String nameKey) {
    List<Reason> reasons = new ArrayList<>();
    boolean sameAddress =
        !addressKey.isEmpty() && addressKey.equals(PlaceMatching.addressKey(place.addressLine()));
    if (sameAddress) reasons.add(Reason.SAME_ADDRESS);
    if (place.distance() <= NEARBY_METERS) reasons.add(Reason.NEARBY);
    Double nameSimilarity =
        nameKey == null
            ? null
            : rounded(PlaceMatching.similarity(nameKey, PlaceMatching.nameKey(place.name())));
    if (nameSimilarity != null
        && nameSimilarity >= SIMILAR_NAME
        && place.distance() <= SIMILAR_NAME_METERS) reasons.add(Reason.SIMILAR_NAME);
    return new Match(place, sameAddress, nameSimilarity, reasons);
  }

  private Map<UUID, List<CandidateOffer>> offers(
      List<Match> matches,
      DuplicateQuery query,
      Visibility visibility,
      MapSqlParameterSource params) {
    Map<UUID, List<CandidateOffer>> result = new LinkedHashMap<>();
    if (matches.isEmpty()) return result;
    String conditions = query.conditions() == null ? null : PlaceMatching.text(query.conditions());
    params.addValue("places", matches.stream().map(match -> match.place().id()).toList());
    jdbc.query(
        """
        SELECT o.id,o.place_id,o.status::text AS status,o.conditions,o.discount_type::text AS discount_type,
          o.discount_value,o.valid_until
        FROM offers o JOIN places p ON p.id=o.place_id
        WHERE o.place_id IN (:places) %s
        ORDER BY o.place_id,o.status,o.id
        """
            .formatted(visibility == Visibility.PUBLIC ? "AND " + PUBLIC_OFFER : ""),
        params,
        rs -> {
          String offerConditions = rs.getString("conditions");
          result
              .computeIfAbsent(rs.getObject("place_id", UUID.class), ignored -> new ArrayList<>())
              .add(
                  new CandidateOffer(
                      rs.getObject("id", UUID.class),
                      OfferStatus.valueOf(rs.getString("status")),
                      offerConditions,
                      DiscountType.valueOf(rs.getString("discount_type")),
                      rs.getBigDecimal("discount_value"),
                      rs.getObject("valid_until", LocalDate.class),
                      conditions == null
                          ? null
                          : rounded(
                              PlaceMatching.similarity(
                                  conditions, PlaceMatching.text(offerConditions)))));
        });
    return result;
  }

  private static Candidate candidate(Match match, List<CandidateOffer> offers) {
    List<Reason> reasons = new ArrayList<>(match.reasons());
    if (offers.stream()
        .anyMatch(offer ->
            offer.conditionsSimilarity() != null
                && offer.conditionsSimilarity() >= SIMILAR_CONDITIONS))
      reasons.add(Reason.SIMILAR_OFFER);
    NearPlace place = match.place();
    return new Candidate(
        place.id(),
        place.name(),
        place.city(),
        place.addressLine(),
        place.location(),
        place.categoryCode(),
        (int) Math.round(place.distance()),
        match.nameSimilarity(),
        List.copyOf(reasons),
        List.copyOf(offers));
  }

  private static double rounded(double value) {
    return Math.round(value * 100) / 100.0;
  }
}
