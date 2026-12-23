-- Optional TRON dispatch journal. An unresolved sender lane is exclusive on each pinned network.
-- A NULL guard is permitted only after the node acknowledged and local effects were committed.
CREATE TABLE IF NOT EXISTS wallet_tron_submission (
  network_ref BINARY(32) NOT NULL,
  scope_ref BINARY(32) NOT NULL,
  source_ref BINARY(32) NOT NULL,
  fingerprint BINARY(32) NOT NULL,
  attempt CHAR(36) NOT NULL,
  phase VARCHAR(24) NOT NULL,
  active_guard TINYINT DEFAULT NULL,
  tx_ref BINARY(32) DEFAULT NULL,
  PRIMARY KEY (network_ref, scope_ref),
  UNIQUE (network_ref, source_ref, active_guard)
) ENGINE=InnoDB;
