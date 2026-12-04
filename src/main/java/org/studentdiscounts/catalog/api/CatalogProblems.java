package org.studentdiscounts.catalog.api;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.util.Optional;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.studentdiscounts.catalog.observability.CorrelationIdFilter;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

public final class CatalogProblems {
  private static final URI ABOUT_BLANK = URI.create("about:blank");

  private CatalogProblems() {}

  public static ProblemDetail problem(int status, String code, HttpServletRequest request) {
    ProblemDetail body = ProblemDetail.forStatus(status);
    body.setType(ABOUT_BLANK);
    body.setProperty("code", code);
    correlationId(request).ifPresent(id -> body.setProperty("correlationId", id));
    return body;
  }

  public static Optional<String> correlationId(HttpServletRequest request) {
    if (request.getAttribute(CorrelationIdFilter.ATTRIBUTE) instanceof String assigned)
      return Optional.of(assigned);
    String supplied = request.getHeader(CorrelationIdFilter.HEADER);
    return CorrelationIdFilter.isSafe(supplied) ? Optional.of(supplied) : Optional.empty();
  }

  public static void write(
      ObjectMapper json,
      HttpServletRequest request,
      HttpServletResponse response,
      int status,
      String code)
      throws IOException {
    ProblemDetail problem = problem(status, code, request);
    ObjectNode body =
        json.createObjectNode()
            .put("type", problem.getType().toString())
            .put("title", problem.getTitle())
            .put("status", status)
            .put("code", code);
    correlationId(request).ifPresent(id -> body.put("correlationId", id));
    response.setStatus(status);
    response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
    json.writeValue(response.getOutputStream(), body);
  }
}
