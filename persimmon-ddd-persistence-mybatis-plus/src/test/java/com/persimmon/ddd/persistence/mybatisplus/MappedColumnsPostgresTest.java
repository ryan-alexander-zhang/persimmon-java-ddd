package com.persimmon.ddd.persistence.mybatisplus;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Every mapped-column scenario again, on PostgreSQL, which converts no parameter by itself. Skipped where there is no Docker. */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(classes = MappedColumnsTest.App.class)
class MappedColumnsPostgresTest extends MappedColumnsTest {
  @Container @ServiceConnection
  static final PostgreSQLContainer<?> DB = new PostgreSQLContainer<>("postgres:16-alpine");
}
