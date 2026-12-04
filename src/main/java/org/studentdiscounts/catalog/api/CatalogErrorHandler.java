package org.studentdiscounts.catalog.api;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

@RestControllerAdvice
public class CatalogErrorHandler {
  @ExceptionHandler(CatalogRequestRejected.class)
  public ResponseEntity<ProblemDetail> rejected(
      CatalogRequestRejected rejection, HttpServletRequest request) {
    return problem(rejection.status(), rejection.code(), request);
  }

  @ExceptionHandler(ResponseStatusException.class)
  public ResponseEntity<ProblemDetail> status(
      ResponseStatusException failure, HttpServletRequest request) {
    int status = failure.getStatusCode().value();
    return problem(status, codeFor(status), request);
  }

  @ExceptionHandler(NoResourceFoundException.class)
  public ResponseEntity<ProblemDetail> unknownPath(HttpServletRequest request) {
    return problem(404, "NOT_FOUND", request);
  }

  @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
  public ResponseEntity<ProblemDetail> method(HttpServletRequest request) {
    return problem(405, "METHOD_NOT_ALLOWED", request);
  }

  @ExceptionHandler(HttpMediaTypeNotAcceptableException.class)
  public ResponseEntity<ProblemDetail> notAcceptable(HttpServletRequest request) {
    return problem(406, "NOT_ACCEPTABLE", request);
  }

  @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
  public ResponseEntity<ProblemDetail> unsupportedBody(HttpServletRequest request) {
    return problem(415, "UNSUPPORTED_MEDIA_TYPE", request);
  }

  @ExceptionHandler(HttpMessageNotReadableException.class)
  public ResponseEntity<ProblemDetail> unreadableBody(HttpServletRequest request) {
    return problem(400, "MALFORMED_REQUEST", request);
  }

  @ExceptionHandler(MethodArgumentTypeMismatchException.class)
  public ResponseEntity<ProblemDetail> malformed(HttpServletRequest request) {
    return problem(400, "MALFORMED_REQUEST", request);
  }

  @ExceptionHandler(DataAccessException.class)
  public ResponseEntity<ProblemDetail> dependency(HttpServletRequest request) {
    return problem(503, "DEPENDENCY_UNAVAILABLE", request);
  }

  @ExceptionHandler(Exception.class)
  public ResponseEntity<ProblemDetail> unexpected(HttpServletRequest request) {
    return problem(500, "INTERNAL_ERROR", request);
  }

  private static ResponseEntity<ProblemDetail> problem(
      int status, String code, HttpServletRequest request) {
    return ResponseEntity.status(status)
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .body(CatalogProblems.problem(status, code, request));
  }

  private static String codeFor(int status) {
    return switch (status) {
      case 400 -> "MALFORMED_REQUEST";
      case 404 -> "NOT_FOUND";
      case 409 -> "CONFLICT";
      case 503 -> "DEPENDENCY_UNAVAILABLE";
      default -> status >= 500 ? "INTERNAL_ERROR" : "REQUEST_REJECTED";
    };
  }
}
