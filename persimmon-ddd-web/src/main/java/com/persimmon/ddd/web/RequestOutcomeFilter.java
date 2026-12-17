package com.persimmon.ddd.web;

import com.persimmon.ddd.application.RequestOutcome;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.UncheckedIOException;
import org.springframework.web.filter.OncePerRequestFilter;

/** Binds a fresh {@link RequestOutcome} to the request's thread for the request, and to no other thread. */
public class RequestOutcomeFilter extends OncePerRequestFilter {
  @Override
  protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    try {
      RequestOutcome.runWith(new RequestOutcome(), () -> {
        try {
          chain.doFilter(request, response);
        } catch (IOException e) {
          throw new UncheckedIOException(e);
        } catch (ServletException e) {
          throw new Wrapped(e);
        }
        return null;
      });
    } catch (UncheckedIOException e) {
      throw e.getCause();
    } catch (Wrapped e) {
      throw (ServletException) e.getCause();
    }
  }

  private static final class Wrapped extends RuntimeException {
    Wrapped(ServletException cause) {
      super(cause);
    }
  }
}
