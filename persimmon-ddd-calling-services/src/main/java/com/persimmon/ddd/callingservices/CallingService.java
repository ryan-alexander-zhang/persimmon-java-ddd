package com.persimmon.ddd.callingservices;

import com.persimmon.ddd.core.DomainException;
import jakarta.servlet.ServletRequest;
import java.util.Collections;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * The calling service a call was authenticated as, and the acting headers it sent, as given. A controller declares a
 * parameter of this type; where no calling service is bound (an unguarded context, an exempt path) the call is
 * answered 401 calling-service.unauthenticated.
 *
 * @param name the service's name in the registry
 * @param acting the configured acting headers the call carried, a blank one left out
 */
public record CallingService(String name, Map<String, String> acting) {
  /** The request attribute the filter binds it under. */
  static final String ATTRIBUTE = CallingService.class.getName();

  /**
   * The calling service bound to this call, for code that has the request rather than a parameter; none bound (an
   * unguarded context, an exempt path) throws, answered 401 calling-service.unauthenticated.
   */
  public static CallingService of(ServletRequest request) {
    if (request.getAttribute(ATTRIBUTE) instanceof CallingService service) {
      return service;
    }
    throw new DomainException(CallingServiceError.UNAUTHENTICATED, "no calling service is bound to this call");
  }

  public CallingService {
    var headers = new TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER);
    if (acting != null) headers.putAll(acting);
    acting = Collections.unmodifiableMap(headers);
  }

  /** The value of one acting header, its name in any case; empty when absent or blank. */
  public Optional<String> acting(String header) {
    return Optional.ofNullable(acting.get(header));
  }
}
