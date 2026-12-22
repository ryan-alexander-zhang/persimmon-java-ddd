-- The relay claims the oldest pending rows; without this every claim reads and sorts all of them.
CREATE INDEX IF NOT EXISTS idx_persimmon_outbox_pending ON persimmon_outbox (sent, created_at, id);
