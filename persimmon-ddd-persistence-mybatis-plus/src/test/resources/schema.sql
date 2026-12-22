CREATE TABLE thing (
  id VARCHAR(64) PRIMARY KEY,
  label VARCHAR(64),
  version BIGINT NOT NULL
);

CREATE TABLE document (
  id VARCHAR(64) PRIMARY KEY,
  code VARCHAR(64) UNIQUE,
  tags VARCHAR(4000),
  status INTEGER,
  source VARCHAR(64),
  edits INTEGER,
  created_at TIMESTAMP,
  updated_at TIMESTAMP,
  version BIGINT NOT NULL
);

CREATE TABLE document_line (
  document VARCHAR(64) NOT NULL,
  sku VARCHAR(64) NOT NULL UNIQUE
);
