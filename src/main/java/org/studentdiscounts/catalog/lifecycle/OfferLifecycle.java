package org.studentdiscounts.catalog.lifecycle;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.studentdiscounts.catalog.api.CatalogRequestRejected;
import org.studentdiscounts.catalog.events.CatalogEvents;
import org.studentdiscounts.catalog.model.Offer;
import org.studentdiscounts.catalog.model.OfferStatus;
import org.studentdiscounts.catalog.model.Place;
import org.studentdiscounts.catalog.persistence.CatalogIds;
import org.studentdiscounts.catalog.persistence.CatalogRepository;

@Service
public class OfferLifecycle {
  static final String REAPPROVED_REASON = "SUBMISSION_REAPPROVED";
  private static final Set<OfferStatus> SUSPENDABLE =
      EnumSet.of(OfferStatus.ACTIVE, OfferStatus.EXPIRED);
  private static final Set<OfferStatus> ARCHIVABLE =
      EnumSet.of(OfferStatus.ACTIVE, OfferStatus.EXPIRED, OfferStatus.SUSPENDED);
  private final CatalogRepository repository;
  private final NamedParameterJdbcTemplate jdbc;
  private final CatalogEvents events;
  private final SubmissionNotices notices;
  private final Clock clock;

  public OfferLifecycle(
      CatalogRepository repository,
      NamedParameterJdbcTemplate jdbc,
      CatalogEvents events,
      SubmissionNotices notices,
      Clock clock) {
    this.repository = repository;
    this.jdbc = jdbc;
    this.events = events;
    this.notices = notices;
    this.clock = clock;
  }

  public enum Action {
    SUSPEND,
    RESTORE,
    ARCHIVE,
    REINSTATE
  }

  public record StatusChange(UUID offerId, OfferStatus previousStatus, OfferStatus status) {}

  public record LifecycleResult(UUID placeId, List<StatusChange> changes) {}

  @Transactional
  public LifecycleResult suspend(UUID offerId, ModeratorCommand command) {
    Offer offer = lockedOffer(offerId);
    if (offer.status() == OfferStatus.SUSPENDED) return unchanged(offer.placeId());
    requireTransition(SUSPENDABLE.contains(offer.status()));
    return finish(
        offer.placeId(), List.of(apply(offer, OfferStatus.SUSPENDED, Action.SUSPEND, command)));
  }

  @Transactional
  public LifecycleResult restore(UUID offerId, ModeratorCommand command) {
    Offer offer = lockedOffer(offerId);
    if (offer.status() == OfferStatus.ACTIVE || offer.status() == OfferStatus.EXPIRED)
      return unchanged(offer.placeId());
    requireTransition(offer.status() == OfferStatus.SUSPENDED);
    if (!hasLiveSibling(offer)) throw new CatalogRequestRejected(409, "REOPEN_REQUIRED");
    Place place = repository.place(offer.placeId()).orElseThrow();
    return finish(
        offer.placeId(),
        List.of(apply(offer, availableStatus(offer, place), Action.RESTORE, command)));
  }

  @Transactional
  public LifecycleResult archiveOffer(UUID offerId, ModeratorCommand command) {
    Offer offer = lockedOffer(offerId);
    if (offer.status() == OfferStatus.ARCHIVED) return unchanged(offer.placeId());
    requireTransition(ARCHIVABLE.contains(offer.status()));
    return finish(
        offer.placeId(), List.of(apply(offer, OfferStatus.ARCHIVED, Action.ARCHIVE, command)));
  }

  @Transactional
  public LifecycleResult archivePlace(UUID placeId, ModeratorCommand command) {
    repository.lockPlace(placeId).orElseThrow(() -> new CatalogRequestRejected(404, "NOT_FOUND"));
    List<StatusChange> changes = new ArrayList<>();
    for (UUID offerId : offerIds(placeId)) {
      Offer offer = repository.lockOffer(offerId).orElseThrow();
      if (ARCHIVABLE.contains(offer.status()))
        changes.add(apply(offer, OfferStatus.ARCHIVED, Action.ARCHIVE, command));
    }
    return finish(placeId, changes);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public List<UUID> reinstate(UUID versionId, String correlationId) {
    var placeIds =
        jdbc.query(
            """
            SELECT DISTINCT place_id FROM offers
            WHERE approved_version_id=:version AND status='SUSPENDED' ORDER BY place_id
            """,
            Map.of("version", versionId),
            (rs, n) -> rs.getObject(1, UUID.class));
    List<UUID> reinstated = new ArrayList<>();
    for (UUID placeId : placeIds) {
      Place place = repository.lockPlace(placeId).orElseThrow();
      List<StatusChange> changes = new ArrayList<>();
      for (UUID offerId : offerIds(placeId)) {
        Offer offer = repository.lockOffer(offerId).orElseThrow();
        if (offer.status() == OfferStatus.SUSPENDED
            && offer.approvedVersionId().equals(versionId)) {
          changes.add(
              record(
                  offer,
                  availableStatus(offer, place),
                  Action.REINSTATE,
                  null,
                  REAPPROVED_REASON,
                  correlationId));
        }
      }
      events.record(placeId, changes.stream().map(StatusChange::offerId).toList());
      changes.forEach(change -> reinstated.add(change.offerId()));
    }
    return reinstated;
  }

  private Offer lockedOffer(UUID offerId) {
    Offer current =
        repository.offer(offerId).orElseThrow(() -> new CatalogRequestRejected(404, "NOT_FOUND"));
    repository.lockPlace(current.placeId()).orElseThrow();
    return repository.lockOffer(offerId).orElseThrow();
  }

  private List<UUID> offerIds(UUID placeId) {
    return jdbc.query(
        "SELECT id FROM offers WHERE place_id=:place ORDER BY id",
        Map.of("place", placeId),
        (rs, n) -> rs.getObject(1, UUID.class));
  }

  private boolean hasLiveSibling(Offer offer) {
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            """
            SELECT EXISTS(SELECT 1 FROM offers WHERE approved_version_id=:version AND id<>:id
              AND status IN ('ACTIVE','EXPIRED'))
            """,
            Map.of("version", offer.approvedVersionId(), "id", offer.id()),
            Boolean.class));
  }

  private OfferStatus availableStatus(Offer offer, Place place) {
    LocalDate today = clock.instant().atZone(place.timezone()).toLocalDate();
    LocalDate validUntil = offer.data().validUntil();
    return validUntil != null && validUntil.isBefore(today)
        ? OfferStatus.EXPIRED
        : OfferStatus.ACTIVE;
  }

  private StatusChange apply(
      Offer offer, OfferStatus target, Action action, ModeratorCommand command) {
    return record(
        offer, target, action, command.actorId(), command.reason(), command.correlationId());
  }

  private StatusChange record(
      Offer offer,
      OfferStatus target,
      Action action,
      UUID actorId,
      String reason,
      String correlationId) {
    Instant now = clock.instant();
    int updated =
        jdbc.update(
            """
            UPDATE offers SET status=cast(:target as offer_status),row_version=row_version+1,updated_at=:now
            WHERE id=:id AND status=cast(:current as offer_status)
            """,
            new MapSqlParameterSource()
                .addValue("target", target.name())
                .addValue("current", offer.status().name())
                .addValue("id", offer.id())
                .addValue("now", Timestamp.from(now)));
    if (updated != 1) throw new IllegalStateException("offer.status");
    jdbc.update(
        """
        INSERT INTO catalog_lifecycle_actions(id,action,offer_id,from_status,to_status,
          approved_version_id,actor_id,reason,correlation_id,occurred_at)
        VALUES(:id,:action,:offer,cast(:from as offer_status),cast(:to as offer_status),
          :version,:actor,:reason,:correlation,:now)
        """,
        new MapSqlParameterSource()
            .addValue("id", CatalogIds.newId())
            .addValue("action", action.name())
            .addValue("offer", offer.id())
            .addValue("from", offer.status().name())
            .addValue("to", target.name())
            .addValue("version", offer.approvedVersionId())
            .addValue("actor", actorId)
            .addValue("reason", reason)
            .addValue("correlation", correlationId)
            .addValue("now", Timestamp.from(now)));
    return new StatusChange(offer.id(), offer.status(), target);
  }

  private LifecycleResult finish(UUID placeId, List<StatusChange> changes) {
    if (changes.isEmpty()) return unchanged(placeId);
    events.record(placeId, changes.stream().map(StatusChange::offerId).toList());
    Collection<UUID> versions = new LinkedHashSet<>();
    for (StatusChange change : changes)
      versions.add(repository.offer(change.offerId()).orElseThrow().approvedVersionId());
    notices.refreshVersions(versions);
    return new LifecycleResult(placeId, List.copyOf(changes));
  }

  private static LifecycleResult unchanged(UUID placeId) {
    return new LifecycleResult(placeId, List.of());
  }

  private static void requireTransition(boolean allowed) {
    if (!allowed) throw new CatalogRequestRejected(409, "INVALID_TRANSITION");
  }
}
