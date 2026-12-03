#!/usr/bin/env bash
(
  set -euo pipefail
  export MYSQL_PWD="$MYSQL_ROOT_PASSWORD"
  mysql=(mysql --protocol=socket -uroot --default-character-set=utf8mb4)

  # Keep schema and catalog fixtures. Skip seed users, blogs and order data.
  sed -n -E \
    -e '/^CREATE TABLE /,/^\) ENGINE/{s/ DEFAULT '\''0000-00-00 00:00:00'\''//g;p;}' \
    -e '/^INSERT INTO `tb_(shop|shop_type|voucher)` VALUES /p' \
    /seed/hmdp.sql | tr -d '\r' | "${mysql[@]}" hmdp

  "${mysql[@]}" hmdp < /seed/migration/V2__reliable_seckill.sql
  "${mysql[@]}" hmdp < /seed/migration/V3__support_bridge.sql
  "${mysql[@]}" <<'SQL'
CREATE DATABASE hmdp_support CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
GRANT ALL ON hmdp_support.* TO 'hmdp'@'%';
SQL
)
