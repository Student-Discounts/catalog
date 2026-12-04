package org.studentdiscounts.catalog.observability;

import org.slf4j.MDC;

public final class CorrelationScope implements AutoCloseable {
  private final String previous;

  private CorrelationScope(String previous) {
    this.previous = previous;
  }

  public static CorrelationScope open(String correlationId) {
    String previous = MDC.get(CorrelationIdFilter.MDC_KEY);
    if (correlationId == null) MDC.remove(CorrelationIdFilter.MDC_KEY);
    else MDC.put(CorrelationIdFilter.MDC_KEY, correlationId);
    return new CorrelationScope(previous);
  }

  @Override
  public void close() {
    if (previous == null) MDC.remove(CorrelationIdFilter.MDC_KEY);
    else MDC.put(CorrelationIdFilter.MDC_KEY, previous);
  }
}
