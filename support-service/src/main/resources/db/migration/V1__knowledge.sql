CREATE TABLE knowledge_policy_lock (
  policy_key VARCHAR(160) PRIMARY KEY
);
CREATE TABLE knowledge_document (
  id VARCHAR(36) PRIMARY KEY,
  policy_key VARCHAR(160) NOT NULL,
  version INT NOT NULL,
  shop_id VARCHAR(80) NOT NULL,
  voucher_id VARCHAR(80),
  topic VARCHAR(80) NOT NULL,
  title VARCHAR(300) NOT NULL,
  content LONGTEXT NOT NULL,
  rules_json LONGTEXT NOT NULL,
  valid_from TIMESTAMP(6) NOT NULL,
  valid_to TIMESTAMP(6),
  status VARCHAR(24) NOT NULL,
  source_kind VARCHAR(32) NOT NULL,
  source_uri VARCHAR(1000) NOT NULL,
  author_id VARCHAR(80) NOT NULL,
  reviewer_id VARCHAR(80),
  checksum VARCHAR(64) NOT NULL,
  state_version BIGINT NOT NULL DEFAULT 0,
  created_at TIMESTAMP(6) NOT NULL,
  CONSTRAINT uq_knowledge_version UNIQUE(policy_key, version)
);
CREATE INDEX ix_knowledge_scope ON knowledge_document(shop_id, voucher_id, status, valid_from);
CREATE TABLE knowledge_chunk (
  id VARCHAR(80) PRIMARY KEY,
  document_id VARCHAR(36) NOT NULL,
  ordinal INT NOT NULL,
  start_char INT NOT NULL,
  end_char INT NOT NULL,
  text_content LONGTEXT NOT NULL,
  vector_json LONGTEXT NOT NULL,
  embedding_identity VARCHAR(500) NOT NULL,
  FOREIGN KEY (document_id) REFERENCES knowledge_document(id),
  CONSTRAINT uq_knowledge_chunk UNIQUE(document_id, ordinal)
);
CREATE TABLE knowledge_index_event (
  document_id VARCHAR(36) PRIMARY KEY,
  state VARCHAR(24) NOT NULL,
  attempts INT NOT NULL DEFAULT 0,
  last_error VARCHAR(80),
  updated_at TIMESTAMP(6) NOT NULL,
  FOREIGN KEY (document_id) REFERENCES knowledge_document(id)
);
CREATE TABLE support_audit (
  id VARCHAR(36) PRIMARY KEY,
  actor_id VARCHAR(80) NOT NULL,
  action VARCHAR(80) NOT NULL,
  target_id VARCHAR(160) NOT NULL,
  detail_json LONGTEXT NOT NULL,
  created_at TIMESTAMP(6) NOT NULL
);
