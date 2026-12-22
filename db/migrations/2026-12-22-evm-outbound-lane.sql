-- Optional EVM durable mode. Apply after outbound-ledger and outbound-daily-budget.
CREATE TABLE IF NOT EXISTS wallet_outbound_evm_lane (
  network_ref VARBINARY(41) NOT NULL,
  account_ref VARBINARY(42) NOT NULL,
  active_intent_id CHAR(36) DEFAULT NULL,
  floor_nonce VARBINARY(20) DEFAULT NULL,
  PRIMARY KEY (network_ref, account_ref),
  FOREIGN KEY (active_intent_id) REFERENCES wallet_outbound_intent (intent_id)
) ENGINE=InnoDB;
