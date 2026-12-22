-- Upgrade existing schemas only. Check SHOW INDEX FROM deposit first; fresh schemas include it.
-- No status or financial data changes. Apply during an appropriate database maintenance window.
CREATE INDEX ix_deposit_pending ON deposit (is_upload, id);
