package com.persimmon.ddd.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Outbox rows, scheduled commands and stored idempotency headers are JSON written by the application's own mapper
 * and are never migrated: the mapper Boot configures must read what an earlier release wrote, and write the same.
 * stored-payload.json was written by Spring Boot 3.5's mapper (Jackson 2), before the move to Boot 4 and Jackson 3.
 */
class StoredJsonTest {
  static final Path FIXTURE = Path.of("src/test/resources/stored-payload.json");

  enum Kind { CREDIT, DEBIT }

  record Line(String sku, int qty, BigDecimal price) {}

  record Payload(
      UUID id,
      long sequence,
      Kind kind,
      Instant at,
      OffsetDateTime offsetAt,
      LocalDate day,
      Duration window,
      BigDecimal amount,
      String note,
      String absent,
      Integer boxed,
      boolean flag,
      List<Line> lines,
      Map<String, List<String>> headers) {}

  static final Payload PAYLOAD = new Payload(
      UUID.fromString("0192a3b4-c5d6-7e8f-9012-3456789abcde"),
      9_007_199_254_740_993L,
      Kind.DEBIT,
      Instant.parse("2026-12-16T08:30:15.123456Z"),
      OffsetDateTime.of(2026, 12, 16, 16, 30, 15, 0, ZoneOffset.ofHours(8)),
      LocalDate.of(2026, 2, 28),
      Duration.ofMinutes(90),
      new BigDecimal("1234.50"),
      "naïve \"quoted\" <tag>",
      null,
      null,
      true,
      List.of(new Line("sku-1", 2, new BigDecimal("0.10"))),
      Map.of("Content-Type", List.of("application/json"), "X-Multi", List.of("a", "b")));

  final ApplicationContextRunner boot =
      new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class));

  @Test
  void bootsMapperReadsAndWritesWhatWasStored() {
    boot.run(context -> {
      JsonMapper json = context.getBean(JsonMapper.class);
      if (Boolean.getBoolean("persimmon.record")) {
        Files.writeString(FIXTURE, json.writerWithDefaultPrettyPrinter().writeValueAsString(PAYLOAD) + "\n");
      }
      String stored = Files.readString(FIXTURE);
      // An OffsetDateTime is read as the same instant; the offset it comes back in is the mapper's.
      assertThat(json.readValue(stored, Payload.class)).usingRecursiveComparison()
          .withComparatorForType(OffsetDateTime.timeLineOrder(), OffsetDateTime.class)
          .isEqualTo(PAYLOAD);
      JsonNode written = json.readTree(json.writeValueAsString(PAYLOAD));
      assertThat(written).isEqualTo(json.readTree(stored));
    });
  }
}
