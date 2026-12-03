CREATE TABLE support_operation (
  id VARCHAR(36) PRIMARY KEY,
  conversation_id VARCHAR(36) NOT NULL,
  task_id VARCHAR(36) NOT NULL,
  owner_id VARCHAR(80) NOT NULL,
  kind VARCHAR(32) NOT NULL,
  order_id VARCHAR(24) NOT NULL,
  parameter_hash CHAR(64) NOT NULL,
  issued_version BIGINT NOT NULL,
  expires_at TIMESTAMP(6) NOT NULL,
  state VARCHAR(24) NOT NULL,
  lease_token VARCHAR(36),
  lease_until TIMESTAMP(6),
  reconcile_attempts INT NOT NULL DEFAULT 0,
  result_json LONGTEXT,
  error_code VARCHAR(80),
  created_at TIMESTAMP(6) NOT NULL,
  updated_at TIMESTAMP(6) NOT NULL,
  UNIQUE(task_id,issued_version,kind,parameter_hash)
);
CREATE INDEX ix_operation_work ON support_operation(state,lease_until);
