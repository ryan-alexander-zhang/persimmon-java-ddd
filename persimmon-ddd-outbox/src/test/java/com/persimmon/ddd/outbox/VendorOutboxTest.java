package com.persimmon.ddd.outbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/** Every outbox scenario again on one vendor's server, and what only a server's own counters show: how much the relay reads. */
abstract class VendorOutboxTest extends OutboxTest {
  /** Selects the rows and index entries of the outbox read on this connection so far. */
  abstract String rowsRead();

  /** Refreshes the statistics the planner goes by. */
  abstract String analyze();

  /**
   * A burst on a table whose statistics date from when nothing was pending: the planner expects next
   * to no pending row, which had it compare every one with every other at each claim, and read them
   * all to find the one it marks sent.
   */
  @Test
  void theRelayReadsTheRowsItTakesAndNotTheWholeBacklog() {
    fill("sent", 3000, true);
    jdbc.execute(analyze());
    fill("pending", 2000, false);
    Instant now = Instant.now();
    long read = tx.execute(s -> {
      long before = jdbc.queryForObject(rowsRead(), Long.class);
      List<OutboxMessage> rows = store.claim(now, now, 10, 10, "token", now.plusSeconds(60));
      assertEquals(10, rows.size());
      store.renew(List.of("token"), now.plusSeconds(120));
      assertTrue(store.scheduleRetry(rows.get(0).eventId(), "token", now.plusSeconds(1)));
      rows.stream().skip(1).forEach(row -> assertTrue(store.markSent(row.eventId(), "token", now)));
      return jdbc.queryForObject(rowsRead(), Long.class) - before;
    });
    assertTrue(read < 500, "relaying 10 rows read " + read);
  }

  private void fill(String name, int rows, boolean sent) {
    Instant oldest = Instant.now().minus(Duration.ofHours(1));
    List<Object[]> values =
        IntStream.range(0, rows)
            .mapToObj(i -> new Object[] {name + "-" + i, Timestamp.from(oldest), "o-" + i, sent, Timestamp.from(oldest.plusMillis(i))})
            .toList();
    tx.executeWithoutResult(s -> jdbc.batchUpdate(
        "INSERT INTO persimmon_outbox (event_id, source, type, version, payload, occurred_at, subject, correlation_id, tenant_id,"
            + " sent, attempts, created_at) VALUES (?, 'ordering', 'ordering.OrderPlaced', 1, '{}', ?, ?, 'c', '__root__', ?, 0, ?)",
        values));
  }
}
