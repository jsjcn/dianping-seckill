CREATE TABLE support_memory_owner (
  owner_id VARCHAR(80) PRIMARY KEY,
  version BIGINT NOT NULL DEFAULT 0
);
CREATE TABLE support_memory (
  id VARCHAR(36) PRIMARY KEY,
  owner_id VARCHAR(80) NOT NULL,
  preference_key VARCHAR(40) NOT NULL,
  preference_value VARCHAR(400) NOT NULL,
  source_kind VARCHAR(24) NOT NULL,
  source_message_id VARCHAR(36),
  expires_at TIMESTAMP(6) NOT NULL,
  created_at TIMESTAMP(6) NOT NULL,
  UNIQUE(owner_id,preference_key)
);
CREATE INDEX ix_memory_expiry ON support_memory(expires_at);
