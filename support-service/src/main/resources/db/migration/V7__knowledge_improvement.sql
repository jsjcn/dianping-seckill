CREATE TABLE knowledge_gap (
  id VARCHAR(36) PRIMARY KEY,
  fingerprint CHAR(64) NOT NULL UNIQUE,
  shop_id VARCHAR(80) NOT NULL,
  voucher_id VARCHAR(80),
  kind VARCHAR(16) NOT NULL,
  question_text VARCHAR(1500) NOT NULL,
  reason_code VARCHAR(80) NOT NULL,
  occurrences INT NOT NULL DEFAULT 1,
  status VARCHAR(32) NOT NULL DEFAULT 'OPEN',
  linked_document_id VARCHAR(36),
  regression_query VARCHAR(1500),
  conditions_json LONGTEXT NOT NULL,
  expected_result VARCHAR(32),
  last_result_json LONGTEXT,
  state_version BIGINT NOT NULL DEFAULT 0,
  created_at TIMESTAMP(6) NOT NULL,
  updated_at TIMESTAMP(6) NOT NULL
);
CREATE INDEX ix_gap_scope ON knowledge_gap(shop_id,status,updated_at);
CREATE TABLE knowledge_gap_event (
  source_id VARCHAR(160) PRIMARY KEY,
  gap_id VARCHAR(36) NOT NULL,
  created_at TIMESTAMP(6) NOT NULL,
  FOREIGN KEY (gap_id) REFERENCES knowledge_gap(id)
);
CREATE TABLE knowledge_gap_regression (
  id VARCHAR(36) PRIMARY KEY,
  gap_id VARCHAR(36) NOT NULL,
  document_id VARCHAR(36) NOT NULL,
  document_version INT NOT NULL,
  checksum CHAR(64) NOT NULL,
  reviewer_id VARCHAR(80) NOT NULL,
  passed BOOLEAN NOT NULL,
  result_json LONGTEXT NOT NULL,
  created_at TIMESTAMP(6) NOT NULL,
  FOREIGN KEY (gap_id) REFERENCES knowledge_gap(id)
);
