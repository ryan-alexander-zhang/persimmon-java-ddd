-- The relay claims the oldest pending rows; without this every claim reads and sorts all of them.
-- Building it blocks writes to the table. Where that takes too long, create it first, by hand, with
-- CREATE INDEX CONCURRENTLY under this name; this then finds it there.
CREATE INDEX IF NOT EXISTS idx_persimmon_outbox_pending ON persimmon_outbox (created_at, id) WHERE sent = FALSE;
