package org.studentdiscounts.catalog.duplicates;

import org.studentdiscounts.catalog.api.CatalogRequestRejected;
import org.studentdiscounts.catalog.model.Location;

public record DuplicateQuery(
    Location location, String name, String addressLine, String conditions, int limit) {
  public static final int DEFAULT_LIMIT = 10;
  public static final int MAX_LIMIT = 20;

  public static DuplicateQuery of(
      Double lat, Double lon, String name, String addressLine, String conditions, Integer limit) {
    if (lat == null || lon == null) throw invalid();
    Location location;
    try {
      location = new Location(lat, lon);
    } catch (IllegalArgumentException outOfRange) {
      throw invalid();
    }
    int size = limit == null ? DEFAULT_LIMIT : limit;
    if (size < 1 || size > MAX_LIMIT) throw invalid();
    return new DuplicateQuery(
        location,
        optional(name, 200),
        optional(addressLine, 300),
        optional(conditions, 2000),
        size);
  }

  private static String optional(String value, int limit) {
    if (value == null || value.isBlank()) return null;
    String stripped = value.strip();
    if (stripped.codePointCount(0, stripped.length()) > limit) throw invalid();
    return stripped;
  }

  private static CatalogRequestRejected invalid() {
    return new CatalogRequestRejected(400, "INVALID_QUERY");
  }
}
