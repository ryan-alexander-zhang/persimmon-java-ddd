package com.persimmon.ddd.web;

import com.persimmon.ddd.application.OutcomeUnknownException;
import com.persimmon.ddd.application.RequestOutcome;
import com.persimmon.ddd.core.DomainException;
import com.persimmon.ddd.core.ErrorCategory;
import com.persimmon.ddd.core.ErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.TypeMismatchException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DatabindException;
import tools.jackson.databind.exc.MismatchedInputException;

/**
 * Every failure leaves as a problem detail. Spring MVC's own exceptions keep their standard
 * mapping from {@link ResponseEntityExceptionHandler}; this adds the domain, validation detail,
 * 503 for an unavailable dependency (a JDBC connection or timeout failure, by type or by SQLState,
 * or Spring's data-access equivalents, anywhere in the cause chain) and the last-resort 500. Every 503 carries
 * {@code Retry-After}. Input the request carried wrongly (an invalid field, an unreadable body, a
 * mistyped field or parameter, a missing required parameter) is one 400 with code {@value Problems#VALIDATION_FAILED} and,
 * where a field is known, {@code errors[].field}.
 */
@RestControllerAdvice
public class WebExceptionHandler extends ResponseEntityExceptionHandler {
  private static final Logger log = LoggerFactory.getLogger(WebExceptionHandler.class);

  private final Problems problems;
  private final UnavailableDependencies unavailable;
  private final UnavailableCodes unavailableCodes;
  private final UnavailableCodes tooLongCodes;

  public WebExceptionHandler(Problems problems) {
    this(problems, new UnavailableDependencies(t -> false, t -> null, Duration.ofSeconds(1)), UnavailableCodes.fixed(null));
  }

  /** {@code unavailableCode}, when not null, is the code of every 503 for an unavailable dependency. */
  public WebExceptionHandler(Problems problems, UnavailableDependencies unavailable, String unavailableCode) {
    this(problems, unavailable, UnavailableCodes.fixed(unavailableCode));
  }

  /** {@code unavailableCodes} picks the code of a 503 for an unavailable dependency by the handler's context. */
  public WebExceptionHandler(Problems problems, UnavailableDependencies unavailable, UnavailableCodes unavailableCodes) {
    this(problems, unavailable, unavailableCodes, UnavailableCodes.fixed(null));
  }

  /**
   * {@code tooLongCodes} picks the code of a 504 for a statement its own timeout cut by the handler's context; a
   * context without one answers such a statement 503, as an unavailable dependency.
   */
  public WebExceptionHandler(
      Problems problems, UnavailableDependencies unavailable, UnavailableCodes unavailableCodes,
      UnavailableCodes tooLongCodes) {
    this.problems = problems;
    this.unavailable = unavailable;
    this.unavailableCodes = unavailableCodes;
    this.tooLongCodes = tooLongCodes;
  }

  @ExceptionHandler(DomainException.class)
  public ResponseEntity<ProblemDetail> handleDomain(DomainException ex) {
    return respond(problems.of(ex));
  }

  @ExceptionHandler(Exception.class)
  public ResponseEntity<ProblemDetail> handleUnexpected(Exception ex, HttpServletRequest request) {
    for (Throwable t = ex; t != null; t = t.getCause()) {
      if (t instanceof OutcomeUnknownException unknown) {
        return respond(problems.of(unknown)); // wrapped, it is still the operation's unknown outcome
      }
    }
    String tooLong = statementCut(ex) ? tooLongCodes.of(request) : null;
    if (tooLong != null) {
      log.warn("event=statement_too_long error_type={}", ex.getClass().getName());
      ProblemDetail problem = problems.of(HttpStatus.GATEWAY_TIMEOUT, TOO_LONG, List.of());
      problem.setType(URI.create("/problems/too-long"));
      problem.setTitle("Took too long");
      problem.setProperty("code", tooLong);
      return respond(problem);
    }
    Throwable cause = unavailable.cause(ex);
    if (cause != null) {
      log.warn("event=dependency_unavailable error_type={} cause_type={}", ex.getClass().getName(), cause.getClass().getName());
      return respond(problems.of(new DependencyUnavailable(unavailableCodes.of(request))));
    }
    log.error("unhandled exception while serving a request; answering 500", ex);
    return respond(problems.of(HttpStatus.INTERNAL_SERVER_ERROR, null, List.of()));
  }

  /**
   * A 503 says nothing was done, so it is answered only while no outermost command of the request has committed. A
   * commit that failed after its handler returned may or may not have landed, and a 5xx after a command committed
   * leaves the caller without its outcome: both are 500 {@code store.outcome-unknown}.
   */
  private ProblemDetail afterCommands(ProblemDetail problem) {
    RequestOutcome outcome = RequestOutcome.current().orElse(null);
    if (outcome == null) {
      return problem;
    }
    // A code has one status in every contract, so a 5xx after a commit is not its own code's 500 but the one
    // outcome-unknown: from the caller's side the outcome is unknown either way.
    if (outcome.commitFailed() || outcome.committed() && problem.getStatus() >= 500) {
      log.warn("event=commit_outcome_unknown commit_failed={} answered_status={}", outcome.commitFailed(), problem.getStatus());
      return problems.of(new OutcomeUnknownException(
          "The change may or may not have been made; read its outcome before sending it again.", null));
    }
    return problem;
  }

  private ResponseEntity<ProblemDetail> respond(ProblemDetail answered) {
    ProblemDetail problem = afterCommands(answered);
    return ResponseEntity.status(problem.getStatus()).headers(retryAfter(problem, new HttpHeaders())).body(problem);
  }

  /** {@code headers} with {@code Retry-After} on a 503 and on nothing else. */
  private HttpHeaders retryAfter(ProblemDetail problem, HttpHeaders headers) {
    headers.remove(HttpHeaders.RETRY_AFTER);
    if (problem.getStatus() == HttpStatus.SERVICE_UNAVAILABLE.value()) {
      headers.set(HttpHeaders.RETRY_AFTER, unavailable.retryAfter());
    }
    return headers;
  }

  private static final String TOO_LONG = "The work took longer than this service allows; it was stopped.";

  /**
   * A statement its own timeout cut: Spring's QueryTimeoutException, JDBC's SQLTimeoutException, or SQLState 57014
   * (PostgreSQL's and H2's cancelled statement). A lost connection or a full pool is not one.
   */
  private static boolean statementCut(Throwable ex) {
    for (Throwable t = ex; t != null; t = t.getCause()) {
      if (isA(t, "org.springframework.dao.QueryTimeoutException") || t instanceof java.sql.SQLTimeoutException
          || t instanceof java.sql.SQLException sql && "57014".equals(sql.getSQLState())) {
        return true;
      }
    }
    return false;
  }

  /** By name: spring-tx is optional here, so its types are never loaded by this class. */
  private static boolean isA(Throwable t, String type) {
    for (Class<?> c = t.getClass(); c != null; c = c.getSuperclass()) {
      if (c.getName().equals(type)) return true;
    }
    return false;
  }

  /** What an unavailable dependency becomes: the configured code, else uncoded, category UNAVAILABLE. */
  private static final class DependencyUnavailable extends DomainException {
    DependencyUnavailable(String code) {
      super(code == null ? null : new UnavailableCode(code), UnavailableDependencies.DETAIL);
    }

    @Override
    protected ErrorCategory fallbackCategory() {
      return ErrorCategory.UNAVAILABLE;
    }
  }

  private record UnavailableCode(String code) implements ErrorCode {
    @Override
    public ErrorCategory category() {
      return ErrorCategory.UNAVAILABLE;
    }
  }

  @Override
  protected ResponseEntity<Object> handleMethodArgumentNotValid(
      MethodArgumentNotValidException ex,
      HttpHeaders headers,
      HttpStatusCode status,
      WebRequest request) {
    List<FieldError> errors =
        ex.getBindingResult().getFieldErrors().stream()
            .map(fe -> new FieldError(fe.getField(), fe.getCode(), fe.getDefaultMessage()))
            .toList();
    return validationFailed(errors, headers, request);
  }

  @Override
  protected ResponseEntity<Object> handleHandlerMethodValidationException(
      HandlerMethodValidationException ex,
      HttpHeaders headers,
      HttpStatusCode status,
      WebRequest request) {
    List<FieldError> errors =
        ex.getParameterValidationResults().stream()
            .flatMap(
                result ->
                    result.getResolvableErrors().stream()
                        .map(
                            err ->
                                new FieldError(
                                    result.getMethodParameter().getParameterName(),
                                    err.getCodes() == null || err.getCodes().length == 0
                                        ? null
                                        : err.getCodes()[0],
                                    err.getDefaultMessage())))
            .toList();
    return validationFailed(errors, headers, request);
  }

  /** A malformed or missing body has no field; a value of the wrong type or format names its path ({@code lines[0].qty}). */
  @Override
  protected ResponseEntity<Object> handleHttpMessageNotReadable(
      HttpMessageNotReadableException ex, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
    if (ex.getCause() instanceof DatabindException mapping && !mapping.getPath().isEmpty()) {
      FieldError error = mapping instanceof MismatchedInputException
          ? new FieldError(path(mapping), "typeMismatch", "has the wrong type or format")
          : new FieldError(path(mapping), "invalid", "is invalid");
      return validationFailed(List.of(error), headers, request);
    }
    return new ResponseEntity<>(problems.invalid("Unreadable request body", List.of()), headers, HttpStatus.BAD_REQUEST);
  }

  /** A path variable, request parameter or header that does not convert to its declared type. */
  @Override
  protected ResponseEntity<Object> handleTypeMismatch(
      TypeMismatchException ex, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
    return validationFailed(
        List.of(new FieldError(ex.getPropertyName(), "typeMismatch", "has the wrong type or format")), headers, request);
  }

  /** A required request parameter that is absent. */
  @Override
  protected ResponseEntity<Object> handleMissingServletRequestParameter(
      MissingServletRequestParameterException ex, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
    return validationFailed(List.of(new FieldError(ex.getParameterName(), "required", "is required")), headers, request);
  }

  private static String path(DatabindException ex) {
    StringBuilder path = new StringBuilder();
    for (JacksonException.Reference reference : ex.getPath()) {
      if (reference.getPropertyName() != null) {
        if (!path.isEmpty()) {
          path.append('.');
        }
        path.append(reference.getPropertyName());
      } else if (reference.getIndex() >= 0) {
        path.append('[').append(reference.getIndex()).append(']');
      }
    }
    return path.toString();
  }

  private ResponseEntity<Object> validationFailed(
      List<FieldError> errors, HttpHeaders headers, WebRequest request) {
    return new ResponseEntity<>(problems.invalid("Validation failed", errors), headers, HttpStatus.BAD_REQUEST);
  }

  /**
   * Stamps the request id on the problem details Spring builds for its own exceptions, and answers its 5xx (a body
   * that could not be written, an async timeout) by the same rule as ours: 500 store.outcome-unknown once an
   * outermost command committed.
   */
  @Override
  protected ResponseEntity<Object> handleExceptionInternal(
      Exception ex, Object body, HttpHeaders headers, HttpStatusCode statusCode, WebRequest request) {
    ResponseEntity<Object> response = super.handleExceptionInternal(ex, body, headers, statusCode, request);
    if (response != null && response.getBody() instanceof ProblemDetail detail) {
      Problems.stamp(detail);
      if (response.getStatusCode().is5xxServerError()) {
        ProblemDetail problem = afterCommands(detail);
        HttpHeaders kept = new HttpHeaders();
        kept.addAll(response.getHeaders());
        return ResponseEntity.status(problem.getStatus()).headers(retryAfter(problem, kept)).body(problem);
      }
    }
    return response;
  }
}
