package com.persimmon.ddd.web;

import com.persimmon.ddd.application.ContextNames;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.springframework.util.ClassUtils;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerExecutionChain;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.util.ServletRequestPathUtils;

/**
 * The code of a 503 for an unavailable dependency: the one configured for the bounded context of
 * the handler the request maps to ({@code persimmon.ddd.web.unavailable.codes.<context>}), else
 * {@code persimmon.ddd.web.unavailable.code}, else none. A filter that answers before MVC asks with
 * its request too, so its 503 carries the code the handler's would have.
 */
public final class UnavailableCodes {
  private final String fallback;
  private final Map<String, String> byContext;
  private final ContextNames contexts;
  private final Supplier<List<HandlerMapping>> mappings;

  /** {@code contexts} and {@code mappings} are only used when {@code byContext} is not empty. */
  public UnavailableCodes(
      String fallback, Map<String, String> byContext, ContextNames contexts, Supplier<List<HandlerMapping>> mappings) {
    this.fallback = fallback;
    this.byContext = byContext == null ? Map.of() : Map.copyOf(byContext);
    this.contexts = contexts;
    this.mappings = mappings;
  }

  /** One code for every request, or none when null. */
  public static UnavailableCodes fixed(String code) {
    return new UnavailableCodes(code, Map.of(), null, List::of);
  }

  /** The code for this request's context, else the fallback, which may be null. */
  public String of(HttpServletRequest request) {
    if (!byContext.isEmpty()) {
      Object handler = handler(request);
      if (handler != null) {
        Class<?> type = handler instanceof HandlerMethod method ? method.getBeanType() : ClassUtils.getUserClass(handler);
        String code = byContext.get(contexts.of(type.getName()));
        if (code != null) {
          return code;
        }
      }
    }
    return fallback;
  }

  /** The handler MVC chose, or, before MVC has run (a filter), the one it would choose; null when there is none. */
  private Object handler(HttpServletRequest request) {
    Object chosen = request.getAttribute(HandlerMapping.BEST_MATCHING_HANDLER_ATTRIBUTE);
    if (chosen != null) {
      return chosen;
    }
    if (!ServletRequestPathUtils.hasParsedRequestPath(request)) {
      ServletRequestPathUtils.parseAndCache(request);
    }
    for (HandlerMapping mapping : mappings.get()) {
      try {
        HandlerExecutionChain chain = mapping.getHandler(request);
        if (chain != null) {
          return chain.getHandler();
        }
      } catch (Exception e) {
        return null;
      }
    }
    return null;
  }
}
