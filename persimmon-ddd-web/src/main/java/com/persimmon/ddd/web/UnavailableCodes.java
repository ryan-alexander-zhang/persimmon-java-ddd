package com.persimmon.ddd.web;

import com.persimmon.ddd.application.ContextNames;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.springframework.web.servlet.HandlerMapping;

/**
 * The code of a 503 for an unavailable dependency: the one configured for the bounded context of
 * the handler the request maps to ({@code persimmon.ddd.web.unavailable.codes.<context>}), else
 * {@code persimmon.ddd.web.unavailable.code}, else none. A filter that answers before MVC asks with
 * its request too, so its 503 carries the code the handler's would have.
 */
public final class UnavailableCodes {
  private final String fallback;
  private final Map<String, String> byContext;
  private final HandlerContexts handlers;

  /** {@code contexts} and {@code mappings} are only used when {@code byContext} is not empty. */
  public UnavailableCodes(
      String fallback, Map<String, String> byContext, ContextNames contexts, Supplier<List<HandlerMapping>> mappings) {
    this.fallback = fallback;
    this.byContext = byContext == null ? Map.of() : Map.copyOf(byContext);
    this.handlers = new HandlerContexts(contexts, mappings);
  }

  /** One code for every request, or none when null. */
  public static UnavailableCodes fixed(String code) {
    return new UnavailableCodes(code, Map.of(), null, List::of);
  }

  /** The code for this request's context, else the fallback, which may be null. */
  public String of(HttpServletRequest request) {
    if (!byContext.isEmpty()) {
      String code = handlers.of(request).map(byContext::get).orElse(null);
      if (code != null) {
        return code;
      }
    }
    return fallback;
  }
}
