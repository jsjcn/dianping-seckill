-- Run ONCE against an existing database, after stopping old consumers and reconciling old reservations.
-- Preflight: this query must return no rows. Resolve duplicates before ALTER TABLE.
SELECT user_id, voucher_id, COUNT(*) AS duplicate_count
FROM tb_voucher_order GROUP BY user_id, voucher_id HAVING COUNT(*) > 1;

ALTER TABLE tb_voucher_order ADD UNIQUE KEY uk_user_voucher (user_id, voucher_id);

CREATE TABLE IF NOT EXISTS tb_seckill_request (
    id BIGINT NOT NULL PRIMARY KEY,
    user_id BIGINT UNSIGNED NOT NULL,
    voucher_id BIGINT UNSIGNED NOT NULL,
    accepted_at BIGINT NOT NULL,
    state VARCHAR(16) NOT NULL,
    reason VARCHAR(64) NULL,
    redis_synced TINYINT NOT NULL DEFAULT 0,
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    KEY idx_sync (redis_synced, id),
    KEY idx_expire (state, accepted_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS tb_seckill_publish (
    voucher_id BIGINT UNSIGNED NOT NULL PRIMARY KEY,
    initial_stock INT NOT NULL,
    begin_at BIGINT NOT NULL,
    end_at BIGINT NOT NULL,
    activity_state VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    redis_synced TINYINT NOT NULL DEFAULT 0,
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    KEY idx_publish (redis_synced, voucher_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- Existing activities are intentionally NOT republished automatically. See docs/seckill-reliability.md.
