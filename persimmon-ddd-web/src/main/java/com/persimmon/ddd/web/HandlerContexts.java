package com.persimmon.ddd.web;

import com.persimmon.ddd.application.ContextNames;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import org.springframework.util.ClassUtils;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerExecutionChain;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.util.ServletRequestPathUtils;

/**
 * The bounded context of the handler a request maps to, never read from its path. A filter, which runs before MVC,
 * gets the handler MVC would choose.
 */
public final class HandlerContexts {
  private final ContextNames contexts;
  private final Supplier<List<HandlerMapping>> mappings;

  public HandlerContexts(ContextNames contexts, Supplier<List<HandlerMapping>> mappings) {
    this.contexts = contexts;
    this.mappings = mappings;
  }

  /** The handler's context; empty when no handler maps the request. */
  public Optional<String> of(HttpServletRequest request) {
    return handler(request).map(this::of);
  }

  /** A handler's context. */
  public String of(Object handler) {
    Class<?> type = handler instanceof HandlerMethod method ? method.getBeanType() : ClassUtils.getUserClass(handler);
    return contexts.of(type.getName());
  }

  /** The handler MVC chose, or, before MVC has run (a filter), the one it would choose; empty when there is none. */
  public Optional<Object> handler(HttpServletRequest request) {
    return Optional.ofNullable(find(request));
  }

  private Object find(HttpServletRequest request) {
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
