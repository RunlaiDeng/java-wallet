#!/usr/bin/env bash
set -euo pipefail
umask 077

# Disposable CI only. The compose file has a unique volume and nothing is deployed.
: "${GITHUB_ACTIONS:?This script is scoped to a dedicated GitHub test runner}"
test_env=.wallet-candidate/smoke.env
compose=(docker compose --env-file "$test_env" --project-name "wallet-ack-${GITHUB_RUN_ID:?}"
         -f .github/ci/deposit-ack.compose.yml)
mkdir -p .wallet-candidate/runtime
cp .github/ci/Dockerfile.verified-jar .wallet-candidate/runtime/Dockerfile
cp build/libs/java-wallet-3.0.0-dev.jar .wallet-candidate/runtime/wallet.jar
cmp build/libs/java-wallet-3.0.0-dev.jar .wallet-candidate/runtime/wallet.jar
# The independent always() workflow cleanup also needs these temporary passwords.
printf 'MYSQL_ROOT_PASSWORD=%s\nDB_PASSWORD=%s\n' "$(openssl rand -hex 24)" "$(openssl rand -hex 24)" > "$test_env"
"${compose[@]}" config --quiet
"${compose[@]}" up -d --build
app_id=$("${compose[@]}" ps --quiet app)
gateway="$(docker inspect --format '{{range .NetworkSettings.Networks}}{{.Gateway}}{{end}}' "$app_id")"
[[ "$gateway" =~ ^[0-9.]+$ ]]

"${compose[@]}" exec -T mysql sh -ec 'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql -u "$MYSQL_USER" "$MYSQL_DATABASE"' <<SQL
SELECT VERSION() AS verified_mysql_version;
INSERT INTO white (ip) VALUES ('$gateway'), ('127.0.0.1');
INSERT INTO user (id, name, access_token) VALUES (17, 'ci-reader', 'isolated-fixture-reader'), (18, 'ci-other', 'isolated-fixture-other');
INSERT INTO token (chain_type,token_symbol) VALUES
  ('ETHEREUM','ETHX'), ('ETHEREUM','COMMON'), ('ETHEREUM','COMMON'),
  ('BITCOIN','BTCX'), ('SOLANA','SOLX'), ('FUTURE_FIXTURE','COMMON'), ('','ORPHAN');
INSERT INTO deposit (id, hash, chain_type, address, amount, confirmations, is_upload) VALUES
  (9007199254740993, 'fixture-hash', 'ETHEREUM', 'fixture-a', 42.250000000000000001, 10, 0),
  (9007199254740994, 'fixture-hash', 'ETHEREUM', 'fixture-b', 1.25, 10, 0);
SQL
base=http://127.0.0.1:18080
health() {
  curl --noproxy '*' -fsS --retry 30 --retry-all-errors --retry-delay 2 "$base/actuator/health" | jq -e '.status == "UP"'
}
reader=(-H 'access_token: isolated-fixture-reader')
pending="$base/wallet/v2/deposits"
ack="$pending/9007199254740993/ack"
health
curl --noproxy '*' -fsS "$base/v3/api-docs" | jq -e '.paths | has("/wallet/v2/deposits")'
# Verify the authenticated route inventory through the exact same compiled JAR and
# disposable MySQL. The catalog deliberately includes unimplemented chain identifiers.
inventory="$base/block_chain/v1/get_chain_capabilities"
legacy="$base/block_chain/v1/get_support_token"
other=(-H 'access_token: isolated-fixture-other')
curl --noproxy '*' -fsS "${other[@]}" "$inventory" | jq -e '
  .code == 200 and .data.liveVerification == "NOT_PERFORMED" and
  .data.schedulerStartupSwitchOn == false and .data.withdrawalGlobalSwitchOn == false and
  (.data.chains | map(select(.chain == "BITCOIN")) | .[0] |
      .catalogSymbols == ["BTCX"] and .nativeDepositScan == "IMPLEMENTED_NOT_SCHEDULED") and
  (.data.chains | map(select(.chain == "ETHEREUM")) | .[0] |
      .catalogSymbols == ["COMMON","ETHX"] and .nativeDepositScan == "SCHEDULER_STAGE_DECLARED") and
  (.data.chains | map(select(.chain == "SOLANA")) | .[0] |
      .catalogSymbols == ["SOLX"] and .addressCreationRoute == false and .nativeWithdrawalRoute == false) and
  (.data.chains | map(select(.chain == "FUTURE_FIXTURE")) | .[0] |
      .catalogSymbols == ["COMMON"] and .nativeDepositScan == "NONE")'
curl --noproxy '*' -fsS "${other[@]}" "$legacy" | jq -e '.code == 200 and (.data.symbol | index("ORPHAN")) != null'
[[ "$(curl --noproxy '*' -sS -o /dev/null -w '%{http_code}' "${reader[@]}" "$inventory")" = 403 ]]
echo 'MySQL 8.4: authenticated backend route inventory preserves exact catalog pairs and distinguishes undeclared routes.'
# These are disabled test scheduler rows only. An audit write failure must roll
# back the configuration edit itself, and the audit list must survive restart.
audit="$base/admin/config/audit-logs"
scheduler_update() {
  curl --noproxy '*' -fsS -X PUT "${other[@]}" "$base/admin/config/scheduler?chain=$1&depositScanEnabled=false&depositScanIntervalMs=$2&sweepEnabled=false&sweepIntervalMs=1000&feeSupplyEnabled=false&feeSupplyIntervalMs=1000"
}
scheduler_update AUDIT_FIXTURE 1000 | jq -e '.code == 200'
scheduler_update AUDIT_FIXTURE 2000 | jq -e '.code == 200'
curl --noproxy '*' -fsS "${other[@]}" "$audit" | jq -e '.code == 200 and (.data | length) == 2 and (.data | map(.key)) == ["AUDIT_FIXTURE","AUDIT_FIXTURE"] and (.data | map(.operator)) == ["18","18"] and (.data | map(.value)) == ["false,2000,false,1000,false,1000","false,1000,false,1000,false,1000"]'
"${compose[@]}" exec -T mysql sh -ec 'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql -u "$MYSQL_USER" "$MYSQL_DATABASE"' <<SQL
INSERT INTO wallet_scheduler_config (chain,deposit_scan_interval_ms) VALUES ('FAIL_EXISTING',1000);
ALTER TABLE wallet_admin_audit_log ADD CONSTRAINT fixture_audit_failure CHECK (target_key NOT LIKE 'FAIL%');
SQL
scheduler_update FAIL_EXISTING 2000 | jq -e '.code != 200'
scheduler_update FAIL_NEW 3000 | jq -e '.code != 200'
rollback=$("${compose[@]}" exec -T mysql sh -ec 'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql -u "$MYSQL_USER" "$MYSQL_DATABASE" -N -s' <<SQL
SELECT CONCAT((SELECT deposit_scan_interval_ms FROM wallet_scheduler_config WHERE chain='FAIL_EXISTING'), ':', (SELECT COUNT(*) FROM wallet_scheduler_config WHERE chain='FAIL_NEW'), ':', (SELECT COUNT(*) FROM wallet_admin_audit_log));
ALTER TABLE wallet_admin_audit_log DROP CHECK fixture_audit_failure;
SQL
)
[[ "$rollback" = "1000:0:2" ]]
# Verify the real read-only dashboard with MySQL's default case-insensitive
# collation. Same-month ETHEREUM versus ethereum must remain separate.
dashboard="$base/admin/get_dashboard"
"${compose[@]}" exec -T mysql sh -ec 'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql -u "$MYSQL_USER" "$MYSQL_DATABASE"' <<SQL
UPDATE deposit SET created_at='2025-12-15 12:00:00' WHERE id IN (9007199254740993,9007199254740994);
INSERT INTO address (address,chain_type) VALUES ('dashboard-fixture-1','DASHBOARD_FIXTURE'),('dashboard-fixture-2','DASHBOARD_FIXTURE'),('dashboard-fixture-3','DASHBOARD_FIXTURE');
INSERT INTO withdraw (hash,chain_type) VALUES ('dashboard-fixture-1','DASHBOARD_FIXTURE'),('dashboard-fixture-2','DASHBOARD_FIXTURE');
INSERT INTO deposit (hash,chain_type,address,created_at,is_upload) VALUES
 ('dashboard-fixture-1','ETHEREUM','dashboard-a','2025-12-15 12:00:00',1),
 ('dashboard-fixture-2','ethereum','dashboard-a','2025-12-15 12:00:00',1),
 ('dashboard-fixture-3',NULL,'dashboard-a',NULL,1),
 ('dashboard-fixture-4','UNKNOWN','dashboard-a',NULL,1),
 ('dashboard-fixture-5','','dashboard-a','2026-02-15 12:00:00',1),
 ('dashboard-fixture-6','ETHEREUM ','dashboard-a','2025-12-15 12:00:00',1);
SQL
curl --noproxy '*' -fsS "${other[@]}" "$dashboard" | jq -e '
  .code == 200 and .data.totalAddress == 3 and .data.totalDeposit == 8 and
  .data.totalWithdraw == 2 and .data.totalTx == 10 and
  .data.pieChart.labels == ["","ETHEREUM","ETHEREUM ","UNKNOWN","ethereum"] and
  .data.pieChart.data == [1,3,1,2,1] and
  .data.areaChart.labels == ["2025-12","2026-2","unknown"] and
  .data.areaChart.data == [5,1,2]'
[[ "$(curl --noproxy '*' -sS -o /dev/null -w '%{http_code}' "${reader[@]}" "$dashboard")" = 403 ]]
"${compose[@]}" exec -T mysql sh -ec 'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql -u "$MYSQL_USER" "$MYSQL_DATABASE"' <<SQL
DELETE FROM deposit WHERE hash IN ('dashboard-fixture-1','dashboard-fixture-2','dashboard-fixture-3','dashboard-fixture-4','dashboard-fixture-5','dashboard-fixture-6');
DELETE FROM address WHERE chain_type='DASHBOARD_FIXTURE';
DELETE FROM withdraw WHERE chain_type='DASHBOARD_FIXTURE';
SQL
echo 'MySQL 8.4: dashboard preserves exact chain labels, unknown buckets and historical row counts through the packaged JAR.'
first="$(curl --noproxy '*' -fsS "${reader[@]}" "$pending?limit=1")"
[[ "$first" = "$(curl --noproxy '*' -fsS "${reader[@]}" "$pending?limit=1")" ]]
jq -e 'length == 1 and .[0].id == "9007199254740993" and .[0].amount == "42.250000000000000001"' <<< "$first"
[[ "$(curl --noproxy '*' -sS -X POST -o /dev/null -w '%{http_code}' -H 'access_token: isolated-fixture-other' "$ack")" = 403 ]]
[[ "$(curl --noproxy '*' -sS -o /dev/null -w '%{http_code}' "${reader[@]}" "$base/wallet/v1/get_hot_address?chain=ETHEREUM&type=100")" = 403 ]]
curl --noproxy '*' -fsS -H 'access_token: isolated-fixture-other' "$base/wallet/v1/get_new_deposit" | jq -e '.code == 509'
[[ "$(curl --noproxy '*' -sS -X POST -o /dev/null -w '%{http_code}' "${reader[@]}" "$pending/ack")" = 400 ]]
# Concurrent duplicate calls act on one row, even before the app restart.
workers=()
for _ in {1..6}; do
  (test "$(curl --noproxy '*' -sS -X POST -o /dev/null -w '%{http_code}' "${reader[@]}" "$ack")" = 204) &
  workers+=("$!")
done
for worker in "${workers[@]}"; do wait "$worker"; done
"${compose[@]}" restart app
health
curl --noproxy '*' -fsS "${other[@]}" "$audit" | jq -e '(.data | map(.key)) == ["AUDIT_FIXTURE","AUDIT_FIXTURE"] and (.data | map(.value)) == ["false,2000,false,1000,false,1000","false,1000,false,1000,false,1000"]'
echo 'MySQL 8.4: two unique durable config audit rows and transaction rollback on failed audit passed, including process restart.'
curl --noproxy '*' -fsS "${reader[@]}" "$pending" | jq -e 'length == 1 and .[0].id == "9007199254740994"'
[[ "$(curl --noproxy '*' -sS -X POST -o /dev/null -w '%{http_code}' "${reader[@]}" "$ack")" = 204 ]]
echo 'MySQL 8.4: exact amounts, non-destructive poll, role rejection, concurrent ACK idempotency and process restart passed.'
