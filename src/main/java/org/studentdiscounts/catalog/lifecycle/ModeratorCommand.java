package org.studentdiscounts.catalog.lifecycle;

import java.util.Objects;
import java.util.UUID;
import org.studentdiscounts.catalog.api.CatalogRequestRejected;

public record ModeratorCommand(UUID actorId, String reason, String correlationId) {
  public static final int MAX_REASON_LENGTH = 2000;

  public ModeratorCommand {
    Objects.requireNonNull(actorId, "actorId");
    reason = reason == null ? "" : reason.strip();
    if (reason.isEmpty() || reason.length() > MAX_REASON_LENGTH)
      throw new CatalogRequestRejected(400, "INVALID_REASON");
  }
}
