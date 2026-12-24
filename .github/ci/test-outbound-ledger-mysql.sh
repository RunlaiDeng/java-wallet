#!/usr/bin/env bash
set -euo pipefail
test "${GITHUB_ACTIONS:-}" = true
[[ "${GITHUB_RUN_ID:-}" =~ ^[0-9]+$ ]]
test_env=.wallet-candidate/smoke.env
test_database="wallet_outbound_fixture_$GITHUB_RUN_ID"
durable_database="wallet_outbound_durable_$GITHUB_RUN_ID"
exposure_database="wallet_outbound_exposure_$GITHUB_RUN_ID"
compose=(docker compose --env-file "$test_env" --project-name "wallet-ack-$GITHUB_RUN_ID"
         -f .github/ci/deposit-ack.compose.yml)
# These temporary fixtures run only against the wallet CI-owned local container.
cat <<SQL | "${compose[@]}" exec -T mysql sh -ec 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -u root'
CREATE DATABASE \`${test_database}\`;
GRANT ALL PRIVILEGES ON \`${test_database}\`.* TO 'wallet'@'%';
CREATE DATABASE \`${durable_database}\`;
GRANT ALL PRIVILEGES ON \`${durable_database}\`.* TO 'wallet'@'%';
CREATE DATABASE \`${exposure_database}\`;
GRANT ALL PRIVILEGES ON \`${exposure_database}\`.* TO 'wallet'@'%';
SQL
for fixture in acknowledged crash concurrent timeout foreign_id preflight_race stale_preflight; do
  schema="wallet_tron_${GITHUB_RUN_ID}_${fixture}"
  cat <<SQL | "${compose[@]}" exec -T mysql sh -ec 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -u root'
CREATE DATABASE \`${schema}\`;
GRANT ALL PRIVILEGES ON \`${schema}\`.* TO 'wallet'@'%';
SQL
done
WALLET_LEDGER_FIXTURE_PASSWORD="$(sed -n 's/^DB_PASSWORD=//p' "$test_env")" \
  ./gradlew --no-daemon --rerun-tasks -PwalletMysqlLedgerReport test --tests com.wallet.test.OutboundLedgerTest --tests com.wallet.test.EvmDurableCoordinatorTest --tests com.wallet.test.EvmWithdrawalEntryPointTest --tests com.wallet.test.EvmExposureResearchTest --tests com.wallet.test.EvmReceiptObservationTest --tests com.wallet.test.TronSubmissionJournalTest
echo 'Real MySQL: durable EVM independent JVM contention, pre-sign crash recovery, all five service balance rechecks, restart, exact limits, acknowledgment, receipt anchors, reorg evidence and unknown-outcome holds passed.'
echo 'Real MySQL: TRON acknowledgement transaction, uncertainty and shared sender hold passed.'
