package com.persimmon.ddd.callingservices;

import com.persimmon.ddd.core.DomainException;
import org.springframework.core.MethodParameter;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

/** A controller's {@link CallingService} parameter: the one the filter bound, else 401 calling-service.unauthenticated. */
public class CallingServiceArgumentResolver implements HandlerMethodArgumentResolver {
  static final String ATTRIBUTE = CallingService.class.getName();

  @Override
  public boolean supportsParameter(MethodParameter parameter) {
    return parameter.getParameterType() == CallingService.class;
  }

  @Override
  public CallingService resolveArgument(MethodParameter parameter, ModelAndViewContainer mavContainer,
      NativeWebRequest webRequest, WebDataBinderFactory binderFactory) {
    Object bound = webRequest.getAttribute(ATTRIBUTE, RequestAttributes.SCOPE_REQUEST);
    if (bound instanceof CallingService service) {
      return service;
    }
    throw new DomainException(CallingServiceError.UNAUTHENTICATED, "no calling service is bound to this call");
  }
}
