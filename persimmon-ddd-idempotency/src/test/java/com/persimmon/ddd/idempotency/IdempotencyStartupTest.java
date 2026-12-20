package com.persimmon.ddd.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.persimmon.ddd.application.UnitOfWork;
import com.persimmon.ddd.idempotency.IdempotencyStore.StoredResponse;
import java.time.Duration;
import java.util.List;
import javax.sql.DataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.defaults.DefaultSqlSessionFactory;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.util.unit.DataSize;
import tools.jackson.databind.json.JsonMapper;

/** What stops the application from starting, so a key is never decided by a rule that cannot hold. */
class IdempotencyStartupTest {
  static ResponseRetention on(String... paths) {
    return new ResponseRetention() {
      @Override
      public List<String> paths() {
        return List.of(paths);
      }

      @Override
      public boolean retain(StoredResponse response) {
        return true;
      }
    };
  }

  static IdempotencyFilter filter(List<ResponseRetention> retentions) {
    return new IdempotencyFilter(mock(IdempotencyStore.class),
        new IdempotencyProperties(true, "Idempotency-Key", Duration.ofHours(24), Duration.ofMinutes(1), false,
            List.of("POST"), DataSize.ofKilobytes(1), List.of(), List.of(), List.of(), -90, List.of(), List.of(), List.of(),
            "idempotency.unavailable", List.of()),
        JsonMapper.builder().build(), retentions, List.of());
  }

  @Test
  void aRetentionNamingNoPathIsRefused() {
    assertThatThrownBy(() -> filter(List.of(on()))).isInstanceOf(IllegalStateException.class).hasMessageContaining("names no path");
  }

  @Test
  void retentionsWithOverlappingPathsAreRefused() {
    assertThatThrownBy(() -> filter(List.of(on("/api2/**"), on("/api2/relays/**"))))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("overlap");
    assertThatThrownBy(() -> filter(List.of(on("/api2/**"), on("/api2/**")))).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void retentionsOnSeparatePathsStart() {
    filter(List.of(on("/api2/**"), on("/gateway/**")));
  }

  static SqlSessionFactory sessionsOver(DataSource dataSource) {
    Configuration configuration = new Configuration(new Environment("test", new SpringManagedTransactionFactory(), dataSource));
    return new DefaultSqlSessionFactory(configuration);
  }

  static <T> org.springframework.beans.factory.ObjectProvider<T> provider(Class<T> type, T bean) {
    StaticListableBeanFactory beans = new StaticListableBeanFactory();
    if (bean != null) beans.addBean(type.getSimpleName(), bean);
    return beans.getBeanProvider(type);
  }

  @Test
  void aKeyStoreOutsideTheUnitOfWorksDatabaseIsRefused() {
    DataSource keys = mock(DataSource.class);
    DataSource commands = mock(DataSource.class);
    assertThatThrownBy(() -> new IdempotencyAutoConfiguration().persimmonIdempotencyKeys(mock(IdempotencyStore.class),
            sessionsOver(keys), provider(UnitOfWork.class, mock(UnitOfWork.class)),
            provider(PlatformTransactionManager.class, new DataSourceTransactionManager(commands))))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("must be in the database");
  }

  @Test
  void aKeyStoreInTheUnitOfWorksDatabaseStarts() {
    DataSource shared = mock(DataSource.class);
    assertThat(new IdempotencyAutoConfiguration().persimmonIdempotencyKeys(mock(IdempotencyStore.class),
        sessionsOver(shared), provider(UnitOfWork.class, mock(UnitOfWork.class)),
        provider(PlatformTransactionManager.class, new DataSourceTransactionManager(shared)))).isNotNull();
  }
}
