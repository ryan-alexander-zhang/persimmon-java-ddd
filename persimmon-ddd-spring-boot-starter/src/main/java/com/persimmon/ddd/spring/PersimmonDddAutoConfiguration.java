package com.persimmon.ddd.spring;

import com.persimmon.ddd.application.CommandBus;
import com.persimmon.ddd.application.CommandInterceptor;
import com.persimmon.ddd.application.DomainEvents;
import com.persimmon.ddd.application.QueryBus;
import com.persimmon.ddd.application.IdempotencyKeys;
import com.persimmon.ddd.application.UnitOfWork;
import com.persimmon.ddd.core.IdGenerator;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Validator;
import java.util.Set;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Every bean is {@code @ConditionalOnMissingBean}: declare your own to replace it. Without a
 * {@link PlatformTransactionManager} there is no unit of work and commands run without a
 * transaction; the aggregate repository then refuses to save.
 */
@AutoConfiguration(
    afterName = {
      "org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration",
      "org.springframework.boot.transaction.autoconfigure.TransactionAutoConfiguration",
      "org.springframework.boot.validation.autoconfigure.ValidationAutoConfiguration"
    })
@EnableConfigurationProperties(CommandProperties.class)
public class PersimmonDddAutoConfiguration {
  @Bean
  @ConditionalOnMissingBean
  public IdGenerator persimmonIdGenerator() {
    return new Uuidv7IdGenerator();
  }

  @Bean
  @ConditionalOnMissingBean
  public DomainEvents persimmonDomainEvents(ApplicationEventPublisher publisher) {
    return new SpringDomainEvents(publisher);
  }

  @Bean
  @ConditionalOnMissingBean
  @ConditionalOnBean(PlatformTransactionManager.class)
  public UnitOfWork persimmonUnitOfWork(PlatformTransactionManager transactionManager) {
    return new TransactionTemplateUnitOfWork(new TransactionTemplate(transactionManager));
  }

  @Bean
  @ConditionalOnMissingBean
  @ConditionalOnBean(UnitOfWork.class)
  public TransactionCommandInterceptor persimmonTransactionCommandInterceptor(
      UnitOfWork unitOfWork, ObjectProvider<IdempotencyKeys> keys) {
    return new TransactionCommandInterceptor(unitOfWork, keys.getIfAvailable());
  }

  @Bean
  @ConditionalOnMissingBean
  public ConflictRetryCommandInterceptor persimmonConflictRetryCommandInterceptor(CommandProperties properties) {
    return new ConflictRetryCommandInterceptor(properties.conflictRetries());
  }

  @Bean
  @ConditionalOnMissingBean
  public LoggingCommandInterceptor persimmonLoggingCommandInterceptor() {
    return new LoggingCommandInterceptor();
  }

  @Bean
  @ConditionalOnMissingBean
  public CommandBus persimmonCommandBus(
      ConfigurableListableBeanFactory beanFactory,
      ObjectProvider<CommandInterceptor> interceptors,
      IdGenerator ids) {
    return new SpringCommandBus(beanFactory, interceptors, ids);
  }

  @Bean
  @ConditionalOnMissingBean
  public QueryBus persimmonQueryBus(ConfigurableListableBeanFactory beanFactory) {
    return new SpringQueryBus(beanFactory);
  }

  @Configuration(proxyBeanMethods = false)
  @ConditionalOnClass(Validator.class)
  static class ValidationConfiguration {
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean(Validator.class)
    public ValidationCommandInterceptor persimmonValidationCommandInterceptor(Validator validator) {
      return new ValidationCommandInterceptor(validator);
    }

    /** The query bus, validating each query as the command bus does; replaces the one below. */
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean(Validator.class)
    public QueryBus persimmonValidatingQueryBus(ConfigurableListableBeanFactory beanFactory, Validator validator) {
      return new SpringQueryBus(beanFactory, query -> {
        Set<ConstraintViolation<Object>> violations = validator.validate(query);
        if (!violations.isEmpty()) {
          throw new ConstraintViolationException(violations);
        }
      });
    }
  }
}
