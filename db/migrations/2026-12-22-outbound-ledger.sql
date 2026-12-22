-- Offline outbound-ledger candidate. Not wired or required by existing wallet startup.
-- Binary identities keep idempotency keys and resource coordinates case-sensitive.
CREATE TABLE IF NOT EXISTS wallet_outbound_intent (
  intent_id CHAR(36) NOT NULL PRIMARY KEY,
  actor_scope VARBINARY(96) NOT NULL,
  network_ref VARBINARY(41) NOT NULL,
  idempotency_key VARBINARY(96) NOT NULL,
  purpose VARCHAR(16) NOT NULL,
  fingerprint BINARY(32) NOT NULL,
  phase VARCHAR(24) NOT NULL,
  tx_ref VARBINARY(64) DEFAULT NULL,
  block_ref VARBINARY(64) DEFAULT NULL,
  UNIQUE (actor_scope, network_ref, idempotency_key)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS wallet_outbound_reservation (
  network_ref VARBINARY(41) NOT NULL,
  resource_kind VARCHAR(16) NOT NULL,
  coordinate VARBINARY(96) NOT NULL,
  intent_id CHAR(36) NOT NULL,
  PRIMARY KEY (network_ref, resource_kind, coordinate),
  FOREIGN KEY (intent_id) REFERENCES wallet_outbound_intent (intent_id)
) ENGINE=InnoDB;
