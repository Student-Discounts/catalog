package org.studentdiscounts.catalog.api;

import java.util.UUID;
import org.springframework.web.bind.annotation.*;
import org.studentdiscounts.catalog.duplicates.DuplicateQuery;
import org.studentdiscounts.catalog.duplicates.PlaceDuplicates;

@RestController
@RequestMapping("/api/v1/catalog")
public class PublicCatalogController {
  private final PublicCatalogQueries queries;
  private final PlaceDuplicates duplicates;

  public PublicCatalogController(PublicCatalogQueries queries, PlaceDuplicates duplicates) {
    this.queries = queries;
    this.duplicates = duplicates;
  }

  @GetMapping("/places/duplicates")
  public PlaceDuplicates.Candidates duplicates(
      @RequestParam(required = false) Double lat,
      @RequestParam(required = false) Double lon,
      @RequestParam(required = false) String name,
      @RequestParam(required = false) String addressLine,
      @RequestParam(required = false) String conditions,
      @RequestParam(required = false) Integer limit) {
    return duplicates.find(
        DuplicateQuery.of(lat, lon, name, addressLine, conditions, limit),
        PlaceDuplicates.Visibility.PUBLIC);
  }

  @GetMapping("/places/{id}")
  public PublicCatalogQueries.PlaceCard place(@PathVariable UUID id) {
    return queries.place(id);
  }
}
