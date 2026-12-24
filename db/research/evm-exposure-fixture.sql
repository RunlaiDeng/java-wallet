-- CI fixture only. Never apply to a production wallet or infer historical monetary holds.
-- Every authorized fixture intent has a separately durable origin marker before reserving a nonce.
CREATE TABLE IF NOT EXISTS wallet_outbound_evm_research_origin (
  intent_id CHAR(36) PRIMARY KEY,
  FOREIGN KEY (intent_id) REFERENCES wallet_outbound_intent (intent_id)
) ENGINE=InnoDB;

-- No release status or deletion API: every row is an unresolved research exposure.
CREATE TABLE IF NOT EXISTS wallet_outbound_evm_exposure (
  intent_id CHAR(36) PRIMARY KEY,
  network_ref VARBINARY(41) NOT NULL,
  account_ref VARBINARY(42) NOT NULL,
  nonce_ref VARBINARY(20) NOT NULL,
  fingerprint BINARY(32) NOT NULL,
  native_principal_wei BINARY(32) NOT NULL,
  native_max_fee_wei BINARY(32) NOT NULL,
  gas_price_wei BINARY(32) NOT NULL,
  gas_limit BINARY(32) NOT NULL,
  tx_to VARBINARY(42) NOT NULL,
  calldata_hash BINARY(32) NOT NULL,
  token_contract VARBINARY(42) DEFAULT NULL,
  token_recipient VARBINARY(42) DEFAULT NULL,
  token_principal_units BINARY(32) DEFAULT NULL,
  tx_ref VARBINARY(64) DEFAULT NULL,
  UNIQUE (network_ref, account_ref),
  FOREIGN KEY (intent_id) REFERENCES wallet_outbound_evm_research_origin (intent_id)
) ENGINE=InnoDB;
