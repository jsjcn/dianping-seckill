-- Apply before enabling SUPPORT_BRIDGE_ENABLED. No original business rows are rewritten.
CREATE TABLE IF NOT EXISTS tb_support_operation (
  operation_id VARCHAR(36) PRIMARY KEY,
  user_id BIGINT UNSIGNED NOT NULL,
  order_id BIGINT NOT NULL,
  parameter_hash CHAR(64) NOT NULL,
  state VARCHAR(24) NOT NULL,
  result_code VARCHAR(64),
  result_json LONGTEXT,
  created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  completed_at TIMESTAMP(6) NULL,
  KEY ix_support_operation_owner(user_id,created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS tb_support_policy_binding (
  voucher_id BIGINT UNSIGNED NOT NULL,
  binding_version BIGINT NOT NULL,
  document_id VARCHAR(36),
  document_version INT,
  checksum CHAR(64),
  effective_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY(voucher_id,binding_version),
  KEY ix_support_binding_time(voucher_id,effective_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS tb_order_policy_snapshot (
  order_id BIGINT PRIMARY KEY,
  voucher_id BIGINT UNSIGNED NOT NULL,
  document_id VARCHAR(36) NOT NULL,
  document_version INT NOT NULL,
  checksum CHAR(64) NOT NULL,
  policy_bound_at TIMESTAMP(6) NOT NULL,
  captured_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
