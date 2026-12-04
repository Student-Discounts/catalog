package org.studentdiscounts.catalog.lifecycle;

public enum PublicationStanding {
  NONE,
  PUBLISHED,
  SUSPENDED,
  ARCHIVED;

  static PublicationStanding of(int live, int suspended, int total) {
    if (total == 0) return NONE;
    if (live > 0) return PUBLISHED;
    if (suspended > 0) return SUSPENDED;
    return ARCHIVED;
  }
}
