CREATE TABLE support_case (
  id VARCHAR(36) PRIMARY KEY,
  conversation_id VARCHAR(36) NOT NULL,
  source_id VARCHAR(80) NOT NULL UNIQUE,
  owner_id VARCHAR(80) NOT NULL,
  shop_id VARCHAR(80),
  order_id VARCHAR(24),
  reason_code VARCHAR(80) NOT NULL,
  status VARCHAR(24) NOT NULL,
  assignee_id VARCHAR(80),
  user_statement LONGTEXT NOT NULL,
  verified_facts_json LONGTEXT NOT NULL,
  missing_slots_json LONGTEXT NOT NULL,
  state_version BIGINT NOT NULL DEFAULT 0,
  created_at TIMESTAMP(6) NOT NULL,
  updated_at TIMESTAMP(6) NOT NULL,
  FOREIGN KEY(conversation_id) REFERENCES support_conversation(id)
);
CREATE INDEX ix_case_queue ON support_case(status,shop_id,updated_at);
CREATE INDEX ix_case_owner ON support_case(owner_id,created_at);
CREATE TABLE support_case_event (
  id VARCHAR(36) PRIMARY KEY,
  case_id VARCHAR(36) NOT NULL,
  actor_id VARCHAR(80) NOT NULL,
  kind VARCHAR(32) NOT NULL,
  content LONGTEXT NOT NULL,
  created_at TIMESTAMP(6) NOT NULL,
  FOREIGN KEY(case_id) REFERENCES support_case(id)
);
