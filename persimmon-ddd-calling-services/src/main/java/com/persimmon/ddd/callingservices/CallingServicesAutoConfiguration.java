package com.persimmon.ddd.callingservices;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.persimmon.ddd.web.HandlerContexts;
import com.persimmon.ddd.web.ProblemCustomizer;
import com.persimmon.ddd.web.Problems;
import com.persimmon.ddd.web.WebAutoConfiguration;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication.Type;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** On once present: no flag turns it off, so no setting left out opens a context. */
@AutoConfiguration(after = WebAutoConfiguration.class)
@ConditionalOnWebApplication(type = Type.SERVLET)
@EnableConfigurationProperties(CallingServicesProperties.class)
public class CallingServicesAutoConfiguration {
  @Bean
  @ConditionalOnMissingBean(name = "persimmonCallingServicesFilter")
  public FilterRegistrationBean<CallingServicesFilter> persimmonCallingServicesFilter(
      CallingServicesProperties properties, HandlerContexts handlers, Problems problems,
      ObjectProvider<ObjectMapper> json, ObjectProvider<ProblemCustomizer> customizers) {
    var registration = new FilterRegistrationBean<>(new CallingServicesFilter(properties, handlers, problems,
        json.getIfAvailable(ObjectMapper::new), customizers.orderedStream().toList()));
    registration.setOrder(properties.filterOrder());
    return registration;
  }

  @Bean
  public WebMvcConfigurer persimmonCallingServiceArgument() {
    return new WebMvcConfigurer() {
      @Override
      public void addArgumentResolvers(List<HandlerMethodArgumentResolver> resolvers) {
        resolvers.add(new CallingServiceArgumentResolver());
      }
    };
  }
}
