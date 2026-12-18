package com.persimmon.ddd.callingservices;

import tools.jackson.core.exc.JacksonIOException;
import tools.jackson.databind.json.JsonMapper;
import com.persimmon.ddd.core.DomainException;
import com.persimmon.ddd.web.HandlerContexts;
import com.persimmon.ddd.web.ProblemCustomizer;
import com.persimmon.ddd.web.Problems;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.security.Principal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.server.PathContainer;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.resource.ResourceHttpRequestHandler;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

/**
 * Authenticates every call mapped to a handler of a guarded context: its bearer credential is compared with every
 * calling service's in constant time, none shortening the rest; none matching is 401 calling-service.unauthenticated,
 * a context its service may not call 403 calling-service.not-permitted. The context is the handler's, never the
 * path's. A call no handler maps, or only Spring's static resource handler, passes as before. Not run on the error
 * dispatch, so an error page rendered for a call is never turned into a 401.
 */
public class CallingServicesFilter extends OncePerRequestFilter {
  private static final Logger log = LoggerFactory.getLogger(CallingServicesFilter.class);
  private static final String BEARER = "bearer ";

  private record Registered(String name, byte[] digest, Set<String> contexts) {
    boolean mayCall(String context) {
      return contexts.contains(CallingServicesProperties.EVERY_CONTEXT) || contexts.contains(context);
    }
  }

  private final HandlerContexts handlers;
  private final Problems problems;
  private final JsonMapper json;
  private final List<ProblemCustomizer> customizers;
  private final List<Registered> services = new ArrayList<>();
  private final Set<String> unguarded;
  private final List<PathPattern> exempt;
  private final List<String> actingHeaders;

  public CallingServicesFilter(CallingServicesProperties properties, HandlerContexts handlers, Problems problems,
      JsonMapper json, List<ProblemCustomizer> customizers) {
    this.handlers = handlers;
    this.problems = problems;
    this.json = json;
    this.customizers = List.copyOf(customizers);
    Map<String, String> byDigest = new LinkedHashMap<>();
    properties.services().forEach((name, service) -> {
      if (service == null || service.credential() == null || service.credential().isBlank()) {
        return; // matches no call
      }
      byte[] digest = sha256(service.credential());
      String other = byDigest.put(new String(digest, StandardCharsets.ISO_8859_1), name);
      if (other != null) {
        throw new IllegalStateException("calling services " + other + " and " + name
            + " share one credential, so a call could not tell them apart");
      }
      services.add(new Registered(name, digest, Set.copyOf(service.contexts())));
    });
    this.unguarded = Set.copyOf(properties.unguardedContexts());
    this.exempt = properties.exemptPaths().stream().map(PathPatternParser.defaultInstance::parse).toList();
    this.actingHeaders = List.copyOf(properties.actingHeaders());
  }

  /** Only a plain path is exempt; path parameters or encoded separators could be a bypass. */
  @Override
  protected boolean shouldNotFilter(HttpServletRequest request) {
    if (exempt.isEmpty()) {
      return false;
    }
    String path = request.getRequestURI().substring(request.getContextPath().length());
    String lower = path.toLowerCase(Locale.ROOT);
    if (path.contains(";") || path.contains("..") || lower.contains("%2") || lower.contains("%5c")) {
      return false;
    }
    PathContainer parsed = PathContainer.parsePath(path);
    return exempt.stream().anyMatch(pattern -> pattern.matches(parsed));
  }

  @Override
  protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    Optional<Object> handler = handlers.handler(request);
    if (handler.isEmpty() || handler.get() instanceof ResourceHttpRequestHandler) {
      chain.doFilter(request, response);
      return;
    }
    String context = handlers.of(handler.get());
    if (unguarded.contains(context)) {
      chain.doFilter(request, response);
      return;
    }
    Registered service = match(request.getHeader(HttpHeaders.AUTHORIZATION));
    if (service == null) {
      refuse(response, CallingServiceError.UNAUTHENTICATED, context, null,
          "the call carried no credential of a calling service");
      return;
    }
    if (!service.mayCall(context)) {
      refuse(response, CallingServiceError.NOT_PERMITTED, context, service.name(),
          "this calling service may not call this context");
      return;
    }
    Map<String, String> acting = new LinkedHashMap<>();
    for (String header : actingHeaders) {
      String value = request.getHeader(header);
      if (value != null && !value.isBlank()) acting.put(header, value);
    }
    request.setAttribute(CallingService.ATTRIBUTE, new CallingService(service.name(), acting));
    chain.doFilter(asPrincipal(request, service.name()), response);
  }

  /**
   * The request with the calling service as its principal, so persimmon-ddd-idempotency scopes a key by the service
   * that sent it: two services sending one key are two claims.
   */
  private static HttpServletRequest asPrincipal(HttpServletRequest request, String service) {
    Principal principal = () -> service;
    return new HttpServletRequestWrapper(request) {
      @Override
      public Principal getUserPrincipal() {
        return principal;
      }
    };
  }

  /** The service whose credential the call carries; every one compared, none shortening the rest. */
  private Registered match(String authorization) {
    if (authorization == null || !authorization.regionMatches(true, 0, BEARER, 0, BEARER.length())) {
      return null;
    }
    String credential = authorization.substring(BEARER.length()).trim();
    if (credential.isEmpty()) {
      return null;
    }
    byte[] presented = sha256(credential);
    Registered matched = null;
    for (Registered service : services) {
      if (MessageDigest.isEqual(presented, service.digest())) matched = service;
    }
    return matched;
  }

  /** Written here, before MVC, as persimmon-ddd-web writes problems: catalog, request id, trace id, customizers. */
  private void refuse(HttpServletResponse response, CallingServiceError error, String context, String service,
      String detail) throws IOException {
    log.info("event=calling_service_refused code={} context={} calling_service={}", error.code(), context, service);
    ProblemDetail body = problems.of(new DomainException(error, detail));
    HttpHeaders headers = new HttpHeaders();
    if (error == CallingServiceError.UNAUTHENTICATED) headers.set(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
    customizers.forEach(customizer -> customizer.customize(body, headers));
    headers.forEach((name, values) -> values.forEach(value -> response.addHeader(name, value)));
    response.setStatus(body.getStatus());
    response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
    try {
      json.writeValue(response.getOutputStream(), body);
    } catch (JacksonIOException wrapped) {
      // Jackson 3 wraps the stream's IOException; the container gets it as it was thrown.
      throw wrapped.getCause() instanceof IOException io ? io : new IOException(wrapped);
    }
  }

  private static byte[] sha256(String credential) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(credential.getBytes(StandardCharsets.UTF_8));
    } catch (NoSuchAlgorithmException absent) {
      throw new IllegalStateException(absent);
    }
  }
}
