-- Optional offline candidate; install after the outbound-ledger migration.
CREATE TABLE IF NOT EXISTS wallet_outbound_day_budget (
  network_ref VARBINARY(41) NOT NULL,
  asset_ref VARBINARY(96) NOT NULL,
  budget_day DATE NOT NULL,
  used_amount BINARY(32) NOT NULL,
  PRIMARY KEY (network_ref, asset_ref, budget_day)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS wallet_outbound_day_hold (
  intent_id CHAR(36) NOT NULL PRIMARY KEY,
  asset_ref VARBINARY(96) NOT NULL,
  budget_day DATE NOT NULL,
  amount BINARY(32) NOT NULL,
  released BOOLEAN NOT NULL DEFAULT FALSE,
  FOREIGN KEY (intent_id) REFERENCES wallet_outbound_intent (intent_id)
) ENGINE=InnoDB;
