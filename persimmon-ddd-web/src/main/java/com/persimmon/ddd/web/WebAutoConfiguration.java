package com.persimmon.ddd.web;

import com.persimmon.ddd.application.ContextNames;
import jakarta.validation.ConstraintViolationException;
import java.time.Duration;
import java.util.List;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfigurationPackages;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication.Type;
import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import tools.jackson.databind.DeserializationFeature;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.env.Environment;
import org.springframework.util.ClassUtils;
import org.springframework.web.servlet.HandlerMapping;

@AutoConfiguration
@ConditionalOnWebApplication(type = Type.SERVLET)
@EnableConfigurationProperties(WebProperties.class)
public class WebAutoConfiguration {
  @Bean
  @ConditionalOnMissingBean
  public Problems persimmonProblems(ObjectProvider<ProblemCatalog> catalogs) {
    return new Problems(catalogs.orderedStream().toList());
  }

  @Bean
  @ConditionalOnMissingBean
  public UnavailableDependencies persimmonUnavailableDependencies(WebProperties properties) {
    Duration retryAfter = properties.unavailable().retryAfter();
    if (ClassUtils.isPresent("org.springframework.dao.DataAccessResourceFailureException", WebAutoConfiguration.class.getClassLoader())) {
      return new UnavailableDependencies(new DataAccessUnavailable(), DataAccessUnavailable::applicationException, retryAfter);
    }
    return new UnavailableDependencies(t -> false, t -> null, retryAfter);
  }

  /** Bounded contexts are the first package under the application's base packages; the deployable's name for anything else. */
  @Bean
  @ConditionalOnMissingBean
  public ContextNames persimmonContextNames(BeanFactory beanFactory, Environment env) {
    return new ContextNames(
        AutoConfigurationPackages.has(beanFactory) ? AutoConfigurationPackages.get(beanFactory) : List.of(),
        env.getProperty("spring.application.name", "persimmon"));
  }

  @Bean
  @ConditionalOnMissingBean
  public HandlerContexts persimmonHandlerContexts(ContextNames contexts, ObjectProvider<HandlerMapping> mappings) {
    return new HandlerContexts(contexts, () -> mappings.orderedStream().toList());
  }

  @Bean
  @ConditionalOnMissingBean
  public UnavailableCodes persimmonUnavailableCodes(
      WebProperties properties, ContextNames contexts, ObjectProvider<HandlerMapping> mappings) {
    WebProperties.Unavailable unavailable = properties.unavailable();
    return new UnavailableCodes(unavailable.code(), unavailable.codes(), contexts, () -> mappings.orderedStream().toList());
  }

  @Bean
  @ConditionalOnMissingBean
  public WebExceptionHandler persimmonWebExceptionHandler(Problems problems, UnavailableDependencies unavailable,
      UnavailableCodes codes, WebProperties properties, ContextNames contexts, ObjectProvider<HandlerMapping> mappings) {
    return new WebExceptionHandler(problems, unavailable, codes,
        new UnavailableCodes(null, properties.tooLong().codes(), contexts, () -> mappings.orderedStream().toList()));
  }

  /** A fraction sent for an integer (an amount in cents) is a 400, never silently truncated. */
  @Bean
  @ConditionalOnMissingBean(name = "persimmonJacksonCustomizer")
  public JsonMapperBuilderCustomizer persimmonJacksonCustomizer() {
    return builder -> builder.disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT);
  }

  @Bean
  @ConditionalOnMissingBean
  public ProblemCustomizerAdvice persimmonProblemCustomizerAdvice(ObjectProvider<ProblemCustomizer> customizers) {
    return new ProblemCustomizerAdvice(customizers.orderedStream().toList());
  }

  @Bean
  @ConditionalOnMissingBean
  public CursorJacksonModule persimmonCursorJacksonModule() {
    return new CursorJacksonModule();
  }

  @Bean
  @ConditionalOnMissingBean(name = "persimmonRequestIdFilter")
  @ConditionalOnProperty(
      prefix = "persimmon.ddd.web.request-id",
      name = "enabled",
      matchIfMissing = true)
  public FilterRegistrationBean<RequestIdFilter> persimmonRequestIdFilter(WebProperties properties) {
    FilterRegistrationBean<RequestIdFilter> registration =
        new FilterRegistrationBean<>(new RequestIdFilter(properties.requestId().header()));
    registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
    return registration;
  }

  /** Before every other persimmon filter, so the idempotency filter and the commands see the same record. */
  @Bean
  @ConditionalOnMissingBean(name = "persimmonRequestOutcomeFilter")
  public FilterRegistrationBean<RequestOutcomeFilter> persimmonRequestOutcomeFilter() {
    FilterRegistrationBean<RequestOutcomeFilter> registration = new FilterRegistrationBean<>(new RequestOutcomeFilter());
    registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 20);
    return registration;
  }

  @Configuration(proxyBeanMethods = false)
  @ConditionalOnClass(ConstraintViolationException.class)
  static class ConstraintViolationConfiguration {
    @Bean
    @ConditionalOnMissingBean
    public ConstraintViolationAdvice persimmonConstraintViolationAdvice(Problems problems) {
      return new ConstraintViolationAdvice(problems);
    }
  }
}
