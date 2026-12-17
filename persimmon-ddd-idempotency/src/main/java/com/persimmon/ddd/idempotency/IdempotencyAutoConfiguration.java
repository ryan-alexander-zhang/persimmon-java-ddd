package com.persimmon.ddd.idempotency;

import tools.jackson.databind.json.JsonMapper;
import com.persimmon.ddd.web.ProblemCustomizer;
import com.persimmon.ddd.web.UnavailableCodes;
import com.persimmon.ddd.web.UnavailableDependencies;
import com.persimmon.ddd.application.IdempotencyKeys;
import com.persimmon.ddd.application.UnitOfWork;
import java.time.Clock;
import javax.sql.DataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.ResourceTransactionManager;
import java.time.Duration;
import org.apache.ibatis.session.SqlSessionFactory;
import org.mybatis.spring.mapper.MapperFactoryBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication.Type;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/** On by default once on the classpath; {@code persimmon.ddd.idempotency.enabled=false} turns it off. */
@AutoConfiguration(afterName = "com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration")
@ConditionalOnWebApplication(type = Type.SERVLET)
@ConditionalOnBean(SqlSessionFactory.class)
@ConditionalOnProperty(prefix = "persimmon.ddd.idempotency", name = "enabled", matchIfMissing = true)
@EnableConfigurationProperties(IdempotencyProperties.class)
@EnableScheduling
public class IdempotencyAutoConfiguration {
  @Bean
  MapperFactoryBean<IdempotencyMapper> persimmonIdempotencyMapper(SqlSessionFactory factory) {
    MapperFactoryBean<IdempotencyMapper> bean = new MapperFactoryBean<>(IdempotencyMapper.class);
    bean.setSqlSessionFactory(factory);
    return bean;
  }

  @Bean
  @ConditionalOnMissingBean
  public IdempotencyStore persimmonIdempotencyStore(IdempotencyMapper mapper, ObjectProvider<JsonMapper> json) {
    return new MybatisIdempotencyStore(mapper, json.getIfAvailable(JsonMapper::new), Clock.systemUTC());
  }

  @Bean
  @ConditionalOnMissingBean(name = "persimmonIdempotencyFilter")
  public FilterRegistrationBean<IdempotencyFilter> persimmonIdempotencyFilter(
      IdempotencyStore store, IdempotencyProperties properties, ObjectProvider<JsonMapper> json, ObjectProvider<ResponseRetention> retentions,
      ObjectProvider<ProblemCustomizer> customizers, ObjectProvider<UnavailableDependencies> unavailable, ReleaseQueue releases,
      ObjectProvider<UnavailableCodes> unavailableCodes) {
    FilterRegistrationBean<IdempotencyFilter> registration = new FilterRegistrationBean<>(new IdempotencyFilter(
        store, properties, json.getIfAvailable(JsonMapper::new), retentions.orderedStream().toList(),
        customizers.orderedStream().toList(),
        unavailable.getIfAvailable(() -> new UnavailableDependencies(t -> false, t -> null, Duration.ofSeconds(1))), releases,
        unavailableCodes.getIfAvailable(() -> UnavailableCodes.fixed(null))));
    registration.setOrder(properties.filterOrder());
    return registration;
  }

  /**
   * Marks keys TAKEN in the outermost command's transaction. Refuses to start unless the key store's DataSource is
   * the one the unit of work's transaction manager commits to: elsewhere the mark would not commit with the command.
   */
  @Bean
  @ConditionalOnMissingBean
  public IdempotencyKeys persimmonIdempotencyKeys(IdempotencyStore store, SqlSessionFactory factory,
      ObjectProvider<UnitOfWork> unitOfWork, ObjectProvider<PlatformTransactionManager> transactionManagers) {
    if (unitOfWork.getIfAvailable() != null) {
      DataSource keys = factory.getConfiguration().getEnvironment().getDataSource();
      PlatformTransactionManager manager = transactionManagers.getIfUnique();
      Object committed = manager instanceof ResourceTransactionManager resource ? resource.getResourceFactory() : null;
      if (committed == null || unwrap(committed) != unwrap(keys)) {
        throw new IllegalStateException("persimmon-ddd-idempotency's key store must be in the database the unit of "
            + "work's transaction manager commits to, so a key's mark commits with its command; found "
            + (manager == null ? "no single transaction manager" : manager.getClass().getName() + " over " + committed)
            + " and the key store over " + keys);
      }
    }
    return new StoreIdempotencyKeys(store);
  }

  private static Object unwrap(Object dataSource) {
    return dataSource instanceof TransactionAwareDataSourceProxy proxy ? proxy.getTargetDataSource() : dataSource;
  }

  @Bean
  public ReleaseQueue persimmonIdempotencyReleases(IdempotencyStore store) {
    return new ReleaseQueue(store);
  }

  @Bean
  public Purge persimmonIdempotencyPurge(IdempotencyStore store) {
    return new Purge(store);
  }

  public static class Purge {
    private final IdempotencyStore store;

    Purge(IdempotencyStore store) {
      this.store = store;
    }

    @Scheduled(fixedDelayString = "${persimmon.ddd.idempotency.purge-delay:1h}")
    public void purge() {
      while (store.deleteExpired(500) == 500) {}
    }
  }
}
