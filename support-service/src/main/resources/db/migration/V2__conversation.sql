CREATE TABLE support_conversation (
  id VARCHAR(36) PRIMARY KEY,
  owner_id VARCHAR(80) NOT NULL,
  mode VARCHAR(24) NOT NULL,
  current_task_id VARCHAR(36) NOT NULL,
  state_version BIGINT NOT NULL DEFAULT 0,
  created_at TIMESTAMP(6) NOT NULL,
  updated_at TIMESTAMP(6) NOT NULL
);
CREATE INDEX ix_conversation_owner ON support_conversation(owner_id,updated_at);
CREATE TABLE support_task (
  id VARCHAR(36) PRIMARY KEY,
  conversation_id VARCHAR(36) NOT NULL,
  state_json LONGTEXT NOT NULL,
  updated_at TIMESTAMP(6) NOT NULL,
  FOREIGN KEY(conversation_id) REFERENCES support_conversation(id)
);
CREATE TABLE support_message (
  id VARCHAR(36) PRIMARY KEY,
  conversation_id VARCHAR(36) NOT NULL,
  client_message_id VARCHAR(80),
  role VARCHAR(16) NOT NULL,
  sequence_no BIGINT NOT NULL,
  content LONGTEXT NOT NULL,
  content_hash VARCHAR(64) NOT NULL,
  created_at TIMESTAMP(6) NOT NULL,
  UNIQUE(conversation_id,client_message_id),
  FOREIGN KEY(conversation_id) REFERENCES support_conversation(id)
);
CREATE INDEX ix_message_conversation ON support_message(conversation_id,sequence_no);
CREATE TABLE support_turn (
  message_id VARCHAR(36) PRIMARY KEY,
  conversation_id VARCHAR(36) NOT NULL,
  expected_version BIGINT NOT NULL,
  state VARCHAR(24) NOT NULL,
  lease_token VARCHAR(36),
  lease_until TIMESTAMP(6),
  attempts INT NOT NULL DEFAULT 0,
  steps INT NOT NULL DEFAULT 0,
  error_code VARCHAR(80),
  response_json LONGTEXT,
  created_at TIMESTAMP(6) NOT NULL,
  updated_at TIMESTAMP(6) NOT NULL,
  FOREIGN KEY(message_id) REFERENCES support_message(id),
  FOREIGN KEY(conversation_id) REFERENCES support_conversation(id)
);
CREATE INDEX ix_turn_pending ON support_turn(state,lease_until,created_at);
CREATE TABLE support_staff (
  user_id VARCHAR(80) PRIMARY KEY,
  role VARCHAR(32) NOT NULL,
  shop_ids_json LONGTEXT NOT NULL,
  enabled BOOLEAN NOT NULL DEFAULT TRUE
);
