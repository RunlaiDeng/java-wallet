-- Schema for an empty MySQL database. Select the target database before running.
-- No users, credentials, transactions, or remote endpoints are seeded.

CREATE TABLE IF NOT EXISTS `address` (
  `id` bigint(20) NOT NULL AUTO_INCREMENT,
  `address` varchar(255) DEFAULT NULL,
  `chain_type` varchar(255) DEFAULT NULL,
  `memo` varchar(255) DEFAULT NULL,
  `wallet_code` varchar(255) DEFAULT NULL,
  `created_at` datetime DEFAULT CURRENT_TIMESTAMP,
  `updated_at` datetime DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  `auto_collect` int(11) DEFAULT '0',
  PRIMARY KEY (`id`) USING BTREE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 ROW_FORMAT=COMPACT;

CREATE TABLE IF NOT EXISTS `address_admin` (
  `id` bigint(20) NOT NULL AUTO_INCREMENT,
  `address` varchar(255) DEFAULT NULL,
  `address_type` int(11) DEFAULT NULL COMMENT '100发送200归集',
  `chain_type` varchar(255) DEFAULT NULL,
  `wallet_code` varchar(255) DEFAULT NULL COMMENT '发送地址必须有',
  `created_at` datetime DEFAULT CURRENT_TIMESTAMP,
  `updated_at` datetime DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`) USING BTREE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 ROW_FORMAT=COMPACT;

CREATE TABLE IF NOT EXISTS `block_height` (
  `id` bigint(20) NOT NULL AUTO_INCREMENT,
  `created_at` datetime DEFAULT CURRENT_TIMESTAMP,
  `updated_at` datetime DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  `chain_type` varchar(255) DEFAULT NULL,
  `height` bigint(20) DEFAULT NULL,
  PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `config` (
  `id` bigint(20) NOT NULL AUTO_INCREMENT,
  `created_at` datetime DEFAULT CURRENT_TIMESTAMP,
  `updated_at` datetime DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  `config_key` varchar(255) DEFAULT NULL,
  `config_value` varchar(255) DEFAULT NULL,
  `description` varchar(255) DEFAULT NULL,
  `config_group` varchar(255) DEFAULT NULL,
  PRIMARY KEY (`id`) USING BTREE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 ROW_FORMAT=COMPACT;

CREATE TABLE IF NOT EXISTS `deposit` (
  `id` bigint(20) NOT NULL AUTO_INCREMENT,
  `hash` varchar(255) DEFAULT NULL,
  `chain_type` varchar(32) DEFAULT NULL,
  `address` varchar(255) DEFAULT NULL,
  `amount` decimal(64,18) DEFAULT NULL,
  `confirmations` bigint(11) DEFAULT NULL,
  `is_upload` int(11) DEFAULT '0' COMMENT '1已上传 0未上传',
  `token_symbol` varchar(255) DEFAULT NULL,
  `confirm_time` datetime DEFAULT NULL,
  `created_at` datetime DEFAULT CURRENT_TIMESTAMP,
  `updated_at` datetime DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`) USING BTREE,
  KEY `ix_deposit_pending` (`is_upload`, `id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 ROW_FORMAT=COMPACT;

CREATE TABLE IF NOT EXISTS `token` (
  `id` bigint(20) NOT NULL AUTO_INCREMENT,
  `chain_type` varchar(255) DEFAULT NULL,
  `token_symbol` varchar(255) DEFAULT NULL,
  `token_address` varchar(255) DEFAULT NULL,
  `created_at` datetime DEFAULT CURRENT_TIMESTAMP,
  `updated_at` datetime DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  `gas_limit` bigint(11) DEFAULT NULL,
  `min_collect` decimal(64,18) DEFAULT NULL,
  PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `user` (
  `id` bigint(20) NOT NULL AUTO_INCREMENT,
  `name` varchar(255) DEFAULT NULL,
  `password` varchar(255) DEFAULT NULL,
  `created_at` datetime DEFAULT CURRENT_TIMESTAMP,
  `updated_at` datetime DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  `salt` varchar(255) DEFAULT NULL,
  `access_token` varchar(255) DEFAULT NULL,
  PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `wait_collect` (
  `id` bigint(20) NOT NULL AUTO_INCREMENT,
  `address` varchar(255) DEFAULT NULL,
  `token_symbol` varchar(255) DEFAULT NULL,
  `chain_type` varchar(255) DEFAULT NULL,
  `created_at` datetime DEFAULT CURRENT_TIMESTAMP,
  `updated_at` datetime DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  `send_fee` int(11) DEFAULT '0',
  `send_fee_gas_price` int(11) DEFAULT NULL,
  PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `wait_import` (
  `id` bigint(20) NOT NULL AUTO_INCREMENT,
  `address` varchar(255) DEFAULT NULL,
  `chain_type` varchar(255) DEFAULT NULL,
  `created_at` datetime DEFAULT CURRENT_TIMESTAMP,
  `updated_at` datetime DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `white` (
  `id` bigint(20) NOT NULL AUTO_INCREMENT,
  `created_at` datetime DEFAULT CURRENT_TIMESTAMP,
  `ip` varchar(255) DEFAULT NULL,
  `updated_at` datetime DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `withdraw` (
  `id` bigint(20) NOT NULL AUTO_INCREMENT,
  `hash` varchar(255) DEFAULT NULL,
  `amount` decimal(64,18) DEFAULT NULL,
  `from_address` varchar(255) DEFAULT NULL,
  `to_address` varchar(255) DEFAULT NULL,
  `chain_type` varchar(255) DEFAULT NULL,
  `token_symbol` varchar(255) DEFAULT NULL,
  `withdraw_type` int(11) DEFAULT NULL COMMENT '100提现200归集',
  `created_at` datetime DEFAULT CURRENT_TIMESTAMP,
  `updated_at` datetime DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `wallet_admin_audit_log` (
  `id` bigint(20) NOT NULL AUTO_INCREMENT,
  `operator` varchar(128) DEFAULT NULL,
  `action` varchar(128) DEFAULT NULL,
  `target_key` varchar(255) DEFAULT NULL,
  `after_value` varchar(1024) DEFAULT NULL,
  `request_ip` varchar(128) DEFAULT NULL,
  `user_agent` varchar(512) DEFAULT NULL,
  `create_time` datetime DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `wallet_rpc_config` (
  `id` bigint(20) NOT NULL AUTO_INCREMENT,
  `chain` varchar(64) NOT NULL,
  `rpc_url` varchar(512) DEFAULT NULL,
  `rpc_username` varchar(255) DEFAULT NULL,
  `rpc_password` varchar(255) DEFAULT NULL,
  `rpc_api_key` varchar(255) DEFAULT NULL,
  `rpc_timeout_ms` int(11) DEFAULT NULL,
  `updated_at` datetime DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_wallet_rpc_chain` (`chain`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `wallet_scheduler_config` (
  `id` bigint(20) NOT NULL AUTO_INCREMENT,
  `chain` varchar(64) NOT NULL,
  `deposit_scan_enabled` tinyint(1) DEFAULT 1,
  `deposit_scan_interval_ms` bigint(20) DEFAULT 15000,
  `sweep_enabled` tinyint(1) DEFAULT 0,
  `sweep_interval_ms` bigint(20) DEFAULT 30000,
  `fee_supply_enabled` tinyint(1) DEFAULT 0,
  `fee_supply_interval_ms` bigint(20) DEFAULT 30000,
  `updated_at` datetime DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_wallet_scheduler_chain` (`chain`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `wallet_chain_config` (
  `id` bigint(20) NOT NULL AUTO_INCREMENT,
  `chain` varchar(64) NOT NULL,
  `enabled` tinyint(1) DEFAULT 1,
  `deposit_scan_enabled` tinyint(1) DEFAULT 1,
  `withdraw_enabled` tinyint(1) DEFAULT 0,
  `signing_backend` varchar(32) NOT NULL DEFAULT 'TOKENCORE' COMMENT 'TOKENCORE|EXTERNAL',
  `confirmations` int(11) DEFAULT 12,
  `start_block` bigint(20) DEFAULT 0,
  `current_block` bigint(20) DEFAULT 0,
  `scan_batch_size` int(11) DEFAULT 100,
  `scan_interval_ms` bigint(20) DEFAULT 15000,
  `updated_at` datetime DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_wallet_chain_chain` (`chain`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `wallet_sweep_config` (
  `id` bigint(20) NOT NULL AUTO_INCREMENT,
  `chain` varchar(64) NOT NULL,
  `sweep_enabled` tinyint(1) DEFAULT 0,
  `sweep_to_address` varchar(255) DEFAULT NULL,
  `min_sweep_amount` varchar(64) DEFAULT '0',
  `reserve_amount` varchar(64) DEFAULT '0',
  PRIMARY KEY (`id`), UNIQUE KEY `uk_wallet_sweep_chain` (`chain`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `wallet_withdraw_config` (
  `id` bigint(20) NOT NULL AUTO_INCREMENT,
  `chain` varchar(64) NOT NULL,
  `withdraw_enabled` tinyint(1) DEFAULT 0,
  `manual_review_enabled` tinyint(1) DEFAULT 1,
  `max_auto_withdraw_amount` varchar(64) DEFAULT '0',
  `daily_withdraw_limit` varchar(64) DEFAULT '0',
  PRIMARY KEY (`id`), UNIQUE KEY `uk_wallet_withdraw_chain` (`chain`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `wallet_fee_supply_config` (
  `id` bigint(20) NOT NULL AUTO_INCREMENT,
  `chain` varchar(64) NOT NULL,
  `fee_supply_enabled` tinyint(1) DEFAULT 0,
  `fee_supply_from_address` varchar(255) DEFAULT NULL,
  `min_gas_balance` varchar(64) DEFAULT '0',
  `target_gas_balance` varchar(64) DEFAULT '0',
  PRIMARY KEY (`id`), UNIQUE KEY `uk_wallet_fee_supply_chain` (`chain`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `wallet_security_config` (
  `id` bigint(20) NOT NULL AUTO_INCREMENT,
  `allow_export_private_key` tinyint(1) DEFAULT 0,
  `export_private_key_require2fa` tinyint(1) DEFAULT 1,
  `allow_update_rpc_by_admin` tinyint(1) DEFAULT 1,
  PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
