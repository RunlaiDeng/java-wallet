-- Optional evidence-only table; apply after the opt-in outbound intent migration.
-- An anchor is immutable. A canonical mismatch can only set its reorg marker.
-- No triggers, payout-state transitions, transaction secrets or balance changes.
CREATE TABLE IF NOT EXISTS wallet_evm_receipt_observation (
  intent_id CHAR(36) NOT NULL PRIMARY KEY,
  tx_ref VARBINARY(64) NOT NULL,
  block_height VARBINARY(20) NOT NULL,
  block_ref VARBINARY(64) NOT NULL,
  tx_index INT NOT NULL,
  execution_status TINYINT NOT NULL,
  reorged TINYINT NOT NULL DEFAULT 0,
  FOREIGN KEY (intent_id) REFERENCES wallet_outbound_intent (intent_id)
) ENGINE=InnoDB;
