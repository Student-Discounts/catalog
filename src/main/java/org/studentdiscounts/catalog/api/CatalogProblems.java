package org.studentdiscounts.catalog.api;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

public final class CatalogProblems {
  private static final URI ABOUT_BLANK = URI.create("about:blank");
  private static final String CORRELATION_HEADER = "X-Correlation-ID";
  private static final Pattern CORRELATION_ID = Pattern.compile("[A-Za-z0-9._-]{1,64}");

  private CatalogProblems() {}

  public static ProblemDetail problem(int status, String code, HttpServletRequest request) {
    ProblemDetail body = ProblemDetail.forStatus(status);
    body.setType(ABOUT_BLANK);
    body.setProperty("code", code);
    correlationId(request).ifPresent(id -> body.setProperty("correlationId", id));
    return body;
  }

  public static Optional<String> correlationId(HttpServletRequest request) {
    String value = request.getHeader(CORRELATION_HEADER);
    return value != null && CORRELATION_ID.matcher(value).matches()
        ? Optional.of(value)
        : Optional.empty();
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
