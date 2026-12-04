package org.studentdiscounts.catalog.api;

import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.studentdiscounts.catalog.lifecycle.ModeratorCommand;
import org.studentdiscounts.catalog.lifecycle.OfferLifecycle;
import org.studentdiscounts.catalog.lifecycle.OfferLifecycle.LifecycleResult;

@RestController
@RequestMapping("/api/v1/catalog/moderation")
public class ModerationCatalogController {
  private final ModerationCatalogQueries queries;
  private final OfferLifecycle lifecycle;

  public ModerationCatalogController(ModerationCatalogQueries queries, OfferLifecycle lifecycle) {
    this.queries = queries;
    this.lifecycle = lifecycle;
  }

  public record ReasonRequest(String reason) {}

  @GetMapping("/offers/{id}")
  public ModerationCatalogQueries.OfferState offer(@PathVariable UUID id) {
    return queries.offer(id);
  }

  @GetMapping("/places/{id}")
  public ModerationCatalogQueries.PlaceState place(@PathVariable UUID id) {
    return queries.place(id);
  }

  @PostMapping("/offers/{id}/suspend")
  public LifecycleResult suspend(
      @PathVariable UUID id,
      @RequestBody ReasonRequest body,
      @AuthenticationPrincipal Jwt token,
      HttpServletRequest request) {
    return lifecycle.suspend(id, command(body, token, request));
  }

  @PostMapping("/offers/{id}/restore")
  public LifecycleResult restore(
      @PathVariable UUID id,
      @RequestBody ReasonRequest body,
      @AuthenticationPrincipal Jwt token,
      HttpServletRequest request) {
    return lifecycle.restore(id, command(body, token, request));
  }

  @PostMapping("/offers/{id}/archive")
  public LifecycleResult archiveOffer(
      @PathVariable UUID id,
      @RequestBody ReasonRequest body,
      @AuthenticationPrincipal Jwt token,
      HttpServletRequest request) {
    return lifecycle.archiveOffer(id, command(body, token, request));
  }

  @PostMapping("/places/{id}/archive")
  public LifecycleResult archivePlace(
      @PathVariable UUID id,
      @RequestBody ReasonRequest body,
      @AuthenticationPrincipal Jwt token,
      HttpServletRequest request) {
    return lifecycle.archivePlace(id, command(body, token, request));
  }

  private static ModeratorCommand command(
      ReasonRequest body, Jwt token, HttpServletRequest request) {
    return new ModeratorCommand(
        UUID.fromString(token.getSubject()),
        body == null ? null : body.reason(),
        CatalogProblems.correlationId(request).orElse(null));
  }
}
