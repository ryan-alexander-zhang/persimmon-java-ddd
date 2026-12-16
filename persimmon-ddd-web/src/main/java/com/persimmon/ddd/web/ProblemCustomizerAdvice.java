package com.persimmon.ddd.web;

import java.net.URI;
import java.util.List;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

/**
 * Runs the {@link ProblemCustomizer}s on a problem detail Spring MVC is about to write. Where it names none, gives it
 * {@code type} about:blank and the request path as {@code instance}, as Spring Framework 6 did and 7 no longer does.
 */
@RestControllerAdvice
public class ProblemCustomizerAdvice implements ResponseBodyAdvice<Object> {
  private final List<ProblemCustomizer> customizers;

  public ProblemCustomizerAdvice(List<ProblemCustomizer> customizers) {
    this.customizers = customizers;
  }

  @Override
  public boolean supports(MethodParameter returnType, Class<? extends HttpMessageConverter<?>> converterType) {
    return true;
  }

  @Override
  public Object beforeBodyWrite(
      Object body,
      MethodParameter returnType,
      MediaType contentType,
      Class<? extends HttpMessageConverter<?>> converterType,
      ServerHttpRequest request,
      ServerHttpResponse response) {
    if (body instanceof ProblemDetail problem) {
      if (problem.getType() == null) {
        problem.setType(Problems.ABOUT_BLANK);
      }
      if (problem.getInstance() == null) {
        problem.setInstance(URI.create(request.getURI().getRawPath()));
      }
      customizers.forEach(c -> c.customize(problem, response.getHeaders()));
    }
    return body;
  }
}
