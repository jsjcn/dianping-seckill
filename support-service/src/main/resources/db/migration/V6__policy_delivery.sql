CREATE TABLE support_policy_delivery (
  voucher_id VARCHAR(24) PRIMARY KEY,
  shop_id VARCHAR(80) NOT NULL,
  sequence_no BIGINT NOT NULL DEFAULT 0,
  fingerprint VARCHAR(160) NOT NULL,
  document_id VARCHAR(36),
  document_version INT,
  checksum CHAR(64),
  state VARCHAR(24) NOT NULL,
  lease_token VARCHAR(36),
  lease_until TIMESTAMP(6),
  attempts INT NOT NULL DEFAULT 0,
  error_code VARCHAR(80),
  updated_at TIMESTAMP(6) NOT NULL
);
