package org.studentdiscounts.catalog.api;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.studentdiscounts.catalog.model.Offer;
import org.studentdiscounts.catalog.model.OfferStatus;
import org.studentdiscounts.catalog.persistence.CatalogRepository;

@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class ModerationCatalogQueries {
  private final CatalogRepository repository;
  private final NamedParameterJdbcTemplate jdbc;

  public ModerationCatalogQueries(CatalogRepository repository, NamedParameterJdbcTemplate jdbc) {
    this.repository = repository;
    this.jdbc = jdbc;
  }

  public record LifecycleEntry(
      String action,
      OfferStatus fromStatus,
      OfferStatus toStatus,
      UUID actorId,
      String reason,
      Instant occurredAt) {}

  public record Publication(UUID submissionId, UUID versionId, Integer versionNo) {}

  public record OfferState(
      UUID id,
      UUID placeId,
      OfferStatus status,
      int rowVersion,
      String conditions,
      LocalDate validFrom,
      LocalDate validUntil,
      Instant lastVerifiedAt,
      Publication publication,
      String knownSubmissionStatus,
      List<LifecycleEntry> history) {}

  public record PlaceState(
      UUID id,
      String name,
      String city,
      String addressLine,
      int rowVersion,
      List<OfferState> offers) {}

  public OfferState offer(UUID id) {
    return state(repository.offer(id).orElseThrow(ModerationCatalogQueries::notFound));
  }

  public PlaceState place(UUID id) {
    var place = repository.place(id).orElseThrow(ModerationCatalogQueries::notFound);
    var offers =
        jdbc
            .query(
                "SELECT id FROM offers WHERE place_id=:id ORDER BY created_at,id",
                Map.of("id", id),
                (rs, n) -> rs.getObject(1, UUID.class))
            .stream()
            .map(offerId -> state(repository.offer(offerId).orElseThrow()))
            .toList();
    return new PlaceState(
        place.id(), place.name(), place.city(), place.addressLine(), place.rowVersion(), offers);
  }

  private OfferState state(Offer offer) {
    var publication =
        jdbc
            .query(
                """
                SELECT p.submission_id,p.version_no,s.status FROM catalog_publications p
                LEFT JOIN catalog_submission_state s ON s.submission_id=p.submission_id
                WHERE p.version_id=:version
                """,
                Map.of("version", offer.approvedVersionId()),
                (rs, n) ->
                    new KnownPublication(
                        new Publication(
                            rs.getObject(1, UUID.class),
                            offer.approvedVersionId(),
                            rs.getObject(2, Integer.class)),
                        rs.getString(3)))
            .stream()
            .findFirst()
            .orElse(
                new KnownPublication(new Publication(null, offer.approvedVersionId(), null), null));
    var history =
        jdbc.query(
            """
            SELECT action,from_status::text,to_status::text,actor_id,reason,occurred_at
            FROM catalog_lifecycle_actions WHERE offer_id=:id ORDER BY occurred_at,id
            """,
            Map.of("id", offer.id()),
            (rs, n) ->
                new LifecycleEntry(
                    rs.getString(1),
                    OfferStatus.valueOf(rs.getString(2)),
                    OfferStatus.valueOf(rs.getString(3)),
                    rs.getObject(4, UUID.class),
                    rs.getString(5),
                    rs.getTimestamp(6).toInstant()));
    return new OfferState(
        offer.id(),
        offer.placeId(),
        offer.status(),
        offer.rowVersion(),
        offer.data().conditions(),
        offer.data().validFrom(),
        offer.data().validUntil(),
        offer.lastVerifiedAt(),
        publication.publication(),
        publication.submissionStatus(),
        history);
  }

  private static CatalogRequestRejected notFound() {
    return new CatalogRequestRejected(404, "NOT_FOUND");
  }

  private record KnownPublication(Publication publication, String submissionStatus) {}
}
