package org.studentdiscounts.catalog.publication;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.studentdiscounts.catalog.events.CatalogEvents;
import org.studentdiscounts.catalog.events.WorkflowOutbox;
import org.studentdiscounts.catalog.lifecycle.OfferLifecycle;
import org.studentdiscounts.catalog.model.*;
import org.studentdiscounts.catalog.persistence.CatalogRepository;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

@Service
public class CatalogPublicationService {
  private final CatalogRepository catalog;
  private final NamedParameterJdbcTemplate jdbc;
  private final ObjectMapper json;
  private final Clock clock;
  private final CatalogEvents events;
  private final WorkflowOutbox workflow;
  private final OfferLifecycle lifecycle;

  public CatalogPublicationService(
      CatalogRepository catalog,
      NamedParameterJdbcTemplate jdbc,
      ObjectMapper json,
      Clock clock,
      CatalogEvents events,
      WorkflowOutbox workflow,
      OfferLifecycle lifecycle) {
    this.catalog = catalog;
    this.jdbc = jdbc;
    this.json = json;
    this.clock = clock;
    this.events = events;
    this.workflow = workflow;
    this.lifecycle = lifecycle;
  }

  @Transactional(propagation = org.springframework.transaction.annotation.Propagation.NESTED)
  public PublicationResult publish(ReviewedSubmission reviewed) {
    String hash = fingerprint(reviewed);
    jdbc.update(
        """
        INSERT INTO catalog_publications(version_id,submission_id,version_no,command_hash)
        VALUES(:version,:submission,:no,:hash) ON CONFLICT DO NOTHING
        """,
        Map.of(
            "version",
            reviewed.versionId(),
            "submission",
            reviewed.submissionId(),
            "no",
            reviewed.versionNo(),
            "hash",
            hash));
    var receipts =
        jdbc.query(
            "SELECT * FROM catalog_publications WHERE version_id=:id FOR UPDATE",
            Map.of("id", reviewed.versionId()),
            (rs, n) -> {
              if (!hash.equals(rs.getString("command_hash")))
                throw new CatalogConflict("VERSION_CONTENT_CONFLICT");
              if (rs.getTimestamp("published_at") == null) return new Receipt(null);
              List<UUID> ids =
                  Arrays.stream((Object[]) rs.getArray("offer_ids").getArray())
                      .map(id -> UUID.fromString(id.toString()))
                      .toList();
              return new Receipt(
                  new PublicationResult(
                      rs.getObject("place_id", UUID.class),
                      ids,
                      rs.getTimestamp("published_at").toInstant()));
            });
    if (receipts.isEmpty()) throw new CatalogConflict("VERSION_IDENTITY_CONFLICT");
    if (receipts.getFirst().result() != null) return receipts.getFirst().result();
    Optional<EarlierPublication> earlier =
        reviewed.type() == ReviewedSubmission.Type.CHANGE
            ? Optional.empty()
            : latestEarlierPublication(reviewed);
    Instant now = clock.instant();
    ZoneId zone = ZoneId.of(reviewed.resolvedTimezone());
    for (OfferData offer : reviewed.payload().offers()) {
      if (offer.validUntil() != null
          && offer.validUntil().isBefore(now.atZone(zone).toLocalDate())) {
        throw new CatalogConflict("OFFER_ALREADY_EXPIRED");
      }
    }
    if (!catalog.lockActiveCategory(reviewed.payload().place().categoryCode())) {
      throw new CatalogConflict("CATEGORY_NOT_ACTIVE");
    }
    Place place =
        earlier.isPresent() && reviewed.type() == ReviewedSubmission.Type.NEW_PLACE
            ? republishedPlace(reviewed, earlier.orElseThrow(), zone, now)
            : resolvePlace(reviewed, zone, now);
    Map<UUID, List<UUID>> replaced =
        earlier.isPresent()
            ? lifecycle.replaceEarlierPublications(
                reviewed.submissionId(), reviewed.versionId(), reviewed.correlationId())
            : Map.of();
    List<UUID> ids = new ArrayList<>();
    for (int i = 0; i < reviewed.payload().offers().size(); i++) {
      OfferData data = reviewed.payload().offers().get(i);
      UUID id;
      if (reviewed.type() == ReviewedSubmission.Type.CHANGE) {
        Offer current =
            catalog.lockOffer(data.id()).orElseThrow(() -> new CatalogConflict("OFFER_NOT_FOUND"));
        if (!current.placeId().equals(place.id())
            || current.rowVersion() != reviewed.baseOfferRowVersion()
            || !acceptsChange(current, reviewed)) {
          throw new CatalogConflict("CATALOG_VERSION_CONFLICT");
        }
        catalog.updateOffer(
            current.id(),
            data,
            reviewed.versionId(),
            reviewed.baseOfferRowVersion(),
            current.status(),
            now);
        if (current.status() == OfferStatus.SUSPENDED)
          lifecycle.recordReinstatedByCorrection(current, reviewed.correlationId());
        id = current.id();
      } else {
        id = catalog.insertOffer(place.id(), data, reviewed.versionId(), now);
      }
      final int index = i;
      List<Attachment> attachments =
          reviewed.payload().attachments().stream()
              .filter(a -> a.offerIndex() == null || a.offerIndex() == index)
              .map(a -> new Attachment(a.mediaAssetId(), a.purpose(), 0))
              .toList();
      catalog.saveSnapshot(
          id, new CardSnapshot(place.data(), List.of(data.identified(id)), attachments));
      ids.add(id);
    }
    jdbc.update(
        """
        UPDATE catalog_publications SET place_id=:place,offer_ids=cast(:offers as uuid[]),published_at=:now,
          place_row_version=:placeVersion
        WHERE version_id=:version
        """,
        Map.of(
            "place",
            place.id(),
            "offers",
            "{" + String.join(",", ids.stream().map(UUID::toString).toList()) + "}",
            "now",
            Timestamp.from(now),
            "placeVersion",
            place.rowVersion(),
            "version",
            reviewed.versionId()));
    Set<UUID> changed = new LinkedHashSet<>(ids);
    changed.addAll(replaced.getOrDefault(place.id(), List.of()));
    events.record(place.id(), changed);
    replaced.forEach((otherPlace, offers) -> {
      if (!otherPlace.equals(place.id())) events.record(otherPlace, offers);
    });
    saveOutbox(reviewed, ids);
    return new PublicationResult(place.id(), ids, now);
  }

  private Optional<EarlierPublication> latestEarlierPublication(ReviewedSubmission reviewed) {
    return jdbc
        .query(
            """
            SELECT p.place_id,p.place_row_version,v.payload::text FROM catalog_publications p
            LEFT JOIN catalog_submission_versions v ON v.version_id=p.version_id
            WHERE p.submission_id=:submission AND p.version_id<>:version AND p.published_at IS NOT NULL
            ORDER BY p.version_no DESC LIMIT 1
            """,
            Map.of("submission", reviewed.submissionId(), "version", reviewed.versionId()),
            (rs, n) ->
                new EarlierPublication(
                    rs.getObject(1, UUID.class),
                    rs.getObject(2, Integer.class),
                    rs.getString(3) == null
                        ? null
                        : json.treeToValue(
                            json.readTree(rs.getString(3)).path("place"), PlaceData.class)))
        .stream()
        .findFirst();
  }

  private Place republishedPlace(
      ReviewedSubmission reviewed, EarlierPublication earlier, ZoneId zone, Instant now) {
    Place current =
        catalog
            .lockPlace(earlier.placeId())
            .orElseThrow(() -> new CatalogConflict("PLACE_NOT_FOUND"));
    PlaceData requested = reviewed.payload().place().identified(current.id());
    if (current.data().equals(requested) && current.timezone().equals(zone)) return current;
    if (reviewed.payload().place().equals(earlier.place())) return current;
    if (earlier.placeRowVersion() == null || current.rowVersion() != earlier.placeRowVersion())
      throw new CatalogConflict("PLACE_VERSION_CONFLICT");
    return catalog.updatePlace(requested, zone, current.rowVersion(), now);
  }

  private boolean acceptsChange(Offer current, ReviewedSubmission reviewed) {
    return switch (current.status()) {
      case ACTIVE, EXPIRED -> true;
      case SUSPENDED -> publishedBySubmission(current.approvedVersionId(), reviewed.submissionId());
      case ARCHIVED -> false;
    };
  }

  private boolean publishedBySubmission(UUID versionId, UUID submissionId) {
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            """
            SELECT EXISTS(SELECT 1 FROM catalog_publications
              WHERE version_id=:version AND submission_id=:submission AND published_at IS NOT NULL)
            """,
            Map.of("version", versionId, "submission", submissionId),
            Boolean.class));
  }

  private Place resolvePlace(ReviewedSubmission reviewed, ZoneId zone, Instant now) {
    PlaceData data = reviewed.payload().place();
    if (reviewed.type() == ReviewedSubmission.Type.NEW_PLACE)
      return catalog.insertPlace(data, zone, now);
    Place current =
        catalog.lockPlace(data.id()).orElseThrow(() -> new CatalogConflict("PLACE_NOT_FOUND"));
    if (current.data().equals(data) && current.timezone().equals(zone)) return current;
    if (reviewed.type() != ReviewedSubmission.Type.CHANGE
        || reviewed.basePlaceRowVersion() == null) {
      throw new CatalogConflict("PLACE_VERSION_REQUIRED");
    }
    if (current.rowVersion() != reviewed.basePlaceRowVersion())
      throw new CatalogConflict("PLACE_VERSION_CONFLICT");
    return catalog.updatePlace(data, zone, reviewed.basePlaceRowVersion(), now);
  }

  private void saveOutbox(ReviewedSubmission reviewed, List<UUID> ids) {
    ObjectNode data =
        workflow.reviewedTuple(
            reviewed.submissionId(),
            reviewed.versionId(),
            reviewed.versionNo(),
            reviewed.expectedSubmissionRowVersion());
    var offers = data.putArray("offerIds");
    ids.forEach(value -> offers.add(value.toString()));
    workflow.record("OfferPublished", reviewed.correlationId(), data, reviewed.versionId());
  }

  private String fingerprint(ReviewedSubmission reviewed) {
    ObjectNode tree = json.valueToTree(reviewed);
    tree.remove("correlationId");
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256")
                  .digest(json.writeValueAsString(tree).getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  private record Receipt(PublicationResult result) {}

  private record EarlierPublication(UUID placeId, Integer placeRowVersion, PlaceData place) {}
}
