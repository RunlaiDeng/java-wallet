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
      .catalogSymbols == ["BTCX"] and .nativeDepositScan == "IMPLEMENTED_NOT_SCHEDULED" and
      .osmosisNativeBalanceObservation == "NOT_APPLICABLE" and .solanaNativeBalanceObservation == "NOT_APPLICABLE" and
      .filecoinNativeBalanceObservation == "NOT_APPLICABLE") and
  (.data.chains | map(select(.chain == "ETHEREUM")) | .[0] |
      .catalogSymbols == ["COMMON","ETHX"] and .nativeDepositScan == "SCHEDULER_STAGE_DECLARED") and
  (.data.chains | map(select(.chain == "BITCOINCASH")) | .[0] |
      .nativeWithdrawalRoute == true and .nativeDepositScan == "IMPLEMENTED_NOT_SCHEDULED" and
      .watchOnlyImport == "LEGACY_RPC" and .tokenWithdrawalRoute == "NONE" and
      .bchNativePaymentAdapter == "LEGACY_NODE_SIGNING_TYPED_ADAPTER_NOT_INTEGRATED") and
  (.data.chains | map(select(.chain == "BITCOINSV")) | .[0] |
      .bchNativePaymentAdapter == "NOT_APPLICABLE") and
  (.data.chains | map(select(.chain == "SOLANA")) | .[0] |
      .catalogSymbols == ["SOLX"] and .addressCreationRoute == false and .nativeWithdrawalRoute == false and
      .chainBalanceRoute == false and .chainTransactionHashRoute == false and .nativeDepositScan == "NONE" and
      .solanaNativeBalanceObservation == "NONPRODUCTION_DISABLED" and .osmosisNativeBalanceObservation == "NOT_APPLICABLE") and
  (.data.chains | map(select(.chain == "COSMOS")) | .[0] |
      .addressCreationRoute == false and .nativeWithdrawalRoute == false and
      .chainBalanceRoute == false and .nativeDepositScan == "NONE" and
      .osmosisNativeBalanceObservation == "TESTNET_DISABLED" and .solanaNativeBalanceObservation == "NOT_APPLICABLE") and
  (.data.chains | map(select(.chain == "FILECOIN")) | .[0] |
      .addressCreationRoute == true and .nativeWithdrawalRoute == false and
      .chainBalanceRoute == false and .nativeDepositScan == "NONE" and
      .filecoinNativeBalanceObservation == "CALIBRATION_DISABLED" and
      .osmosisNativeBalanceObservation == "NOT_APPLICABLE" and .solanaNativeBalanceObservation == "NOT_APPLICABLE") and
  (.data.chains | map(select(.chain == "FUTURE_FIXTURE")) | .[0] |
      .catalogSymbols == ["COMMON"] and .nativeDepositScan == "NONE")'
curl --noproxy '*' -fsS "${other[@]}" "$legacy" | jq -e '.code == 200 and (.data.symbol | index("ORPHAN")) != null'
[[ "$(curl --noproxy '*' -sS -o /dev/null -w '%{http_code}' "${reader[@]}" "$inventory")" = 403 ]]
osmo_read="$base/block_chain/v1/get_osmosis_native_balance?address=osmo176g6e3nhvauxe77xawxw7s0kedfrfnl7h6xruh"
curl --noproxy '*' -fsS "${other[@]}" "$osmo_read" | jq -e '.code==509 and .data==""'
[[ "$(curl --noproxy '*' -sS -o /dev/null -w '%{http_code}' "${reader[@]}" "$osmo_read")" = 403 ]]
sol_read="$base/block_chain/v1/get_solana_native_balance?address=11111111111111111111111111111111"
curl --noproxy '*' -fsS "${other[@]}" "$sol_read" | jq -e '.code==509 and .data==""'
[[ "$(curl --noproxy '*' -sS -o /dev/null -w '%{http_code}' "${reader[@]}" "$sol_read")" = 403 ]]
echo 'MySQL 8.4: independent Solana and Osmosis nonproduction observations are both disabled by default; capability flags and restricted readers remain isolated.'
fil_read="$base/block_chain/v1/get_filecoin_native_balance?address=t1zvooz4awlkzml2vgaivkmdtb3pfqcjxdgiavsfq"
curl --noproxy '*' -fsS "${other[@]}" "$fil_read" | jq -e '.code==509 and .data==""'
[[ "$(curl --noproxy '*' -sS -o /dev/null -w '%{http_code}' "${reader[@]}" "$fil_read")" = 403 ]]
echo 'MySQL 8.4: Filecoin Calibration research is separately disabled; capability inventory and dedicated read restrictions verified.'
# Case-insensitive MySQL SQL equality must not define bearer/login identity.
# All values below are disposable synthetic operator fixtures, not live accounts.
profile="$base/admin/get_user"
curl --noproxy '*' -fsS "${other[@]}" "$profile" | jq -e '
  .code == 200 and .data.id == 18 and
  (.data | (has("password") or has("salt") or has("accessToken")) | not)'
folded_count=$("${compose[@]}" exec -T mysql sh -ec 'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql -u "$MYSQL_USER" "$MYSQL_DATABASE" -N -s' <<SQL
SELECT COUNT(*) FROM user WHERE access_token='ISOLATED-FIXTURE-OTHER';
SQL
)
[[ "$folded_count" = 1 ]]
curl --noproxy '*' -fsS -H 'access_token: ISOLATED-FIXTURE-OTHER' "$profile" | jq -e '.code != 200'
[[ "$(curl --noproxy '*' -sS -o /dev/null -w '%{http_code}' -H 'access_token: ISOLATED-FIXTURE-READER' "$base/wallet/v2/deposits")" = 401 ]]
# Official Commons Codec 1.16.0 empty-prefix verifier of the synthetic test password.
legacy_fixture='fixtures$olFhS0MgF/ausP6uw1uLD/'
"${compose[@]}" exec -T mysql sh -ec 'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql -u "$MYSQL_USER" "$MYSQL_DATABASE"' <<SQL
INSERT INTO user (id,name,password,salt,access_token) VALUES
 (91,'FixtureLogin','$legacy_fixture','fixtures','ISOLATED-FIXTURE-OTHER'),
 (92,'fixturelogin','$legacy_fixture','fixtures','fixture-login-lower-token');
SQL
curl --noproxy '*' -fsS -H 'access_token: ISOLATED-FIXTURE-OTHER' "$profile" | jq -e '.code == 200 and .data.id == 91'
curl --noproxy '*' -fsS "${other[@]}" "$profile" | jq -e '.code == 200 and .data.id == 18'
curl --noproxy '*' -fsS "${other[@]}" -H 'access_token: ISOLATED-FIXTURE-OTHER' "$profile" | jq -e '.code != 200'
fixture_login() {
  curl --noproxy '*' -fsS -X POST --data-urlencode "name=$1" --data-urlencode 'password=synthetic test password' "$base/admin/login"
}
fixture_login FixtureLogin | jq -e '.code == 200 and .data == "ISOLATED-FIXTURE-OTHER"'
fixture_login fixturelogin | jq -e '.code == 200 and .data == "fixture-login-lower-token"'
fixture_login FIXTURELOGIN | jq -e '.code != 200'
migrated_count=$("${compose[@]}" exec -T mysql sh -ec 'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql -u "$MYSQL_USER" "$MYSQL_DATABASE" -N -s' <<SQL
SELECT COUNT(*) FROM user WHERE id IN (91,92) AND salt IS NULL AND LEFT(password,LENGTH('{pbkdf2@SpringSecurity_v5_8}'))='{pbkdf2@SpringSecurity_v5_8}';
INSERT INTO user (id,name,password,salt,access_token) VALUES (93,'FixtureLogin','$legacy_fixture','fixtures','fixture-duplicate-name-token');
SQL
)
[[ "$migrated_count" = 2 ]]
fixture_login FixtureLogin | jq -e '.code != 200'
"${compose[@]}" exec -T mysql sh -ec 'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql -u "$MYSQL_USER" "$MYSQL_DATABASE"' <<SQL
DELETE FROM user WHERE id=93;
INSERT INTO user (id,name,access_token) VALUES (94,'FixtureDuplicate','ISOLATED-FIXTURE-OTHER'),(95,'FixtureDuplicateReader','isolated-fixture-reader');
SQL
fixture_login FixtureLogin | jq -e '.code != 200'
curl --noproxy '*' -fsS -H 'access_token: ISOLATED-FIXTURE-OTHER' "$profile" | jq -e '.code != 200'
[[ "$(curl --noproxy '*' -sS -o /dev/null -w '%{http_code}' "${reader[@]}" "$base/wallet/v2/deposits")" = 401 ]]
"${compose[@]}" exec -T mysql sh -ec 'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql -u "$MYSQL_USER" "$MYSQL_DATABASE"' <<SQL
DELETE FROM user WHERE id IN (91,92,94,95);
SQL
echo 'MySQL 8.4: exact unique operator names and bearer values, role isolation, one-header rule, minimal profile and real legacy password upgrade passed.'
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
# Exercise the stored transaction-history endpoint through the compiled JAR.
# Synthetic historical rows are neither chain transactions nor spend requests.
"${compose[@]}" exec -T mysql sh -ec 'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql -u "$MYSQL_USER" "$MYSQL_DATABASE"' <<SQL
INSERT INTO deposit (hash,chain_type,address,amount,created_at,is_upload) VALUES
 ('history-deposit-1','HISTORY_FIXTURE','history-recipient',1.25,'2026-02-01 00:00:00',0),
 ('history-deposit-2','HISTORY_FIXTURE','history-recipient',1.25,'2026-02-01 00:00:00',0),
 ('history-deposit-3','HISTORY_FIXTURE','history-recipient',1.25,'2026-02-01 00:00:00',0),
 ('history-deposit-4','HISTORY_FIXTURE','history-recipient',1.25,'2026-02-01 00:00:00',0),
 ('history-deposit-5','HISTORY_FIXTURE','history-recipient',1.25,'2026-01-01 00:00:00',0);
INSERT INTO withdraw (hash,chain_type,from_address,to_address,amount,created_at,withdraw_type) VALUES
 ('history-withdraw-1','HISTORY_FIXTURE','history-sender','history-recipient',1.25,'2026-02-01 00:00:00',100),
 ('history-withdraw-2','HISTORY_FIXTURE','history-sender','history-recipient',1.25,'2026-02-01 00:00:00',100),
 ('history-collect-1','HISTORY_FIXTURE','history-sender','history-recipient',1.25,'2026-02-01 00:00:00',200),
 ('history-collect-2','HISTORY_FIXTURE','history-sender','history-recipient',1.25,'2026-02-01 00:00:00',200),
 ('history-fee-1','HISTORY_FIXTURE','history-sender','history-recipient',1.25,'2026-02-01 00:00:00',300),
 ('history-fee-2','HISTORY_FIXTURE','history-sender','history-recipient',1.25,'2026-02-01 00:00:00',300);
SQL
history="$base/wallet/v1/get_transaction"
history_page() {
  curl --noproxy '*' -fsS "${other[@]}" "$history?type=$1&page=$2&size=$3"
}
for page in 0 1 2 3; do history_page 100 "$page" 2; done | jq -se '
  all(.[]; .code == 200 and .data.totalElements == 7 and .data.totalPages == 4) and
  (map(.data.content)|add|map(.hash)) == ["history-deposit-4","history-deposit-3","history-deposit-2","history-deposit-1","history-deposit-5","fixture-hash","fixture-hash"] and
  (map(.data.content)|add|all(.type == 100))'
for pair in 200:withdraw 300:collect 400:fee; do
  type=${pair%%:*}; prefix=${pair#*:}
  (history_page "$type" 0 1; history_page "$type" 1 1; history_page "$type" 2 1) | jq -se --argjson type "$type" --arg prefix "$prefix" '
    all(.[]; .code == 200 and .data.totalElements == 2 and .data.totalPages == 2) and
    (map(.data.content)|add|map(.hash)) == ["history-"+$prefix+"-2","history-"+$prefix+"-1"] and
    (map(.data.content)|add|all(.type == $type))'
done
history_page 100 0 251 | jq -e '.code == 501'
history_page 100 -1 10 | jq -e '.code == 501'
history_page 100 2147483647 250 | jq -e '.code == 501'
[[ "$(curl --noproxy '*' -sS -o /dev/null -w '%{http_code}' "${reader[@]}" "$history?type=100&page=0&size=1")" = 403 ]]
history_unchanged=$("${compose[@]}" exec -T mysql sh -ec 'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql -u "$MYSQL_USER" "$MYSQL_DATABASE" -N -s' <<SQL
SELECT CONCAT((SELECT COUNT(*) FROM deposit WHERE chain_type='HISTORY_FIXTURE' AND is_upload=0),':',(SELECT COUNT(*) FROM withdraw WHERE chain_type='HISTORY_FIXTURE'));
DELETE FROM deposit WHERE chain_type='HISTORY_FIXTURE';
DELETE FROM withdraw WHERE chain_type='HISTORY_FIXTURE';
SQL
)
[[ "$history_unchanged" = "5:6" ]]
echo 'MySQL 8.4: all four stored history categories, stable tied-time pages, bounds, reader separation and nonmutating reads passed.'
# Administration browsing is distinct from the destructive legacy deposit
# delivery operation. Use enough disposable records to require multiple pages.
"${compose[@]}" exec -T mysql sh -ec 'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql -u "$MYSQL_USER" "$MYSQL_DATABASE"' <<SQL
INSERT INTO deposit(hash,chain_type,address,token_symbol,amount,created_at,is_upload)
WITH RECURSIVE fixture_numbers(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM fixture_numbers WHERE n<600)
SELECT CASE WHEN n=600 THEN 'admin-page-needle%_Literal' WHEN n=599 THEN 'admin-page-needlexYLiteral' ELSE CONCAT('admin-page-',n) END,
       'ADMIN_PAGE_FIXTURE',CONCAT('admin-recipient-',n),'FIXTURE',1.25,'2026-03-01 00:00:00',1
FROM fixture_numbers ORDER BY n;
SQL
admin_history="$base/admin/get_transaction_page"
admin_page() {
  curl --noproxy '*' -fsS -G "${other[@]}" "$admin_history" --data-urlencode "page=$1" --data-urlencode "size=$2" \
    --data-urlencode "search=$3" --data-urlencode "sort=$4" --data-urlencode "order=$5"
}
# Same-date pages need exact, deterministic primary-key tie breaks.
for page in 0 1; do admin_page "$page" 25 admin-page- createdAt desc; done | jq -se '
  all(.[]; .code==200 and .data.total==600 and (.data.rows|length)==25) and
  .[0].data.rows[0].hash=="admin-page-needle%_Literal" and .[1].data.rows[0].hash=="admin-page-575" and
  (map(.data.rows)|add|map(.id)|unique|length)==50'
admin_page 24 25 admin-page- createdAt desc | jq -e '.code==200 and .data.total==600 and (.data.rows|length)==0'
admin_page 0 10 'NEEDLE%_' id desc | jq -e '.code==200 and .data.total==1 and .data.rows[0].hash=="admin-page-needle%_Literal"'
admin_page 0 10 '2026-03-01' id desc | jq -e '.code==200 and .data.total==600'
admin_page 0 10 fixture-hash id asc | jq -e '.code==200 and .data.total==2 and .data.rows[0].id=="9007199254740993" and .data.rows[0].amount=="42.250000000000000001"'
admin_page 0 101 '' id desc | jq -e '.code==501'
admin_page 0 10 '' walletCode desc | jq -e '.code==501'
[[ "$(curl --noproxy '*' -sS -o /dev/null -w '%{http_code}' "${reader[@]}" "$admin_history?page=0&size=10")" = 403 ]]
curl --noproxy '*' -fsS "$admin_history?page=0&size=10" | jq -e '.code!=200'
# Legacy compatibility is explicit. The new UI does not call this full array.
curl --noproxy '*' -fsS "${other[@]}" "$base/admin/get_transaction_list" | jq -e '.code==200 and (.data|length)==602'
admin_history_unchanged=$("${compose[@]}" exec -T mysql sh -ec 'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql -u "$MYSQL_USER" "$MYSQL_DATABASE" -N -s' <<SQL
SELECT CONCAT((SELECT COUNT(*) FROM deposit WHERE chain_type='ADMIN_PAGE_FIXTURE' AND is_upload=1),':',(SELECT COUNT(*) FROM deposit WHERE hash='fixture-hash' AND is_upload=0));
DELETE FROM deposit WHERE chain_type='ADMIN_PAGE_FIXTURE';
SQL
)
[[ "$admin_history_unchanged" = '600:2' ]]
echo 'MySQL 8.4: admin deposit page preserves 600-record search totals, bounded/tied-time pages, exact IDs/amounts, permissions and unmodified history; legacy complete array stays compatible.'
# The remaining two administration history pages also use the packaged JAR
# against independent stored rows. Never export keys or initiate payments.
"${compose[@]}" exec -T mysql sh -ec 'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql -u "$MYSQL_USER" "$MYSQL_DATABASE"' <<SQL
INSERT INTO address(id,address,chain_type,wallet_code,auto_collect,created_at)
WITH RECURSIVE fixture_numbers(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM fixture_numbers WHERE n<480)
SELECT 9007199254741000+n,
       CASE WHEN n=480 THEN 'addr-page-needle%_Literal' WHEN n=479 THEN 'addr-page-needlexYLiteral' ELSE CONCAT('addr-page-',n) END,
       'ADMIN_ADDRESS_PAGE_FIXTURE',CONCAT('fixture-reference-',n),MOD(n,2),'2026-03-01 00:00:00'
FROM fixture_numbers ORDER BY n;
INSERT INTO withdraw(id,hash,from_address,to_address,chain_type,token_symbol,amount,withdraw_type,created_at)
WITH RECURSIVE fixture_numbers(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM fixture_numbers WHERE n<480)
SELECT 9007199254741000+n,
       CASE WHEN n=480 THEN 'withdraw-page-needle%_Literal' WHEN n=479 THEN 'withdraw-page-needlexYLiteral' ELSE CONCAT('withdraw-page-',n) END,
       CONCAT('fixture-sender-',n),CONCAT('fixture-recipient-',n),'ADMIN_WITHDRAW_PAGE_FIXTURE','FIXTURE',
       CASE WHEN n=480 THEN 42.250000000000000001 WHEN n=479 THEN 2 ELSE 10 END,
       100+MOD(n,3)*100,'2026-03-01 00:00:00'
FROM fixture_numbers ORDER BY n;
SQL
stored_page() {
  curl --noproxy '*' -fsS -G "${other[@]}" "$base/admin/$1" --data-urlencode "page=$2" --data-urlencode "size=$3" \
    --data-urlencode "search=$4" --data-urlencode "sort=$5" --data-urlencode "order=$6"
}
for path in get_addr_page get_withdraw_page; do
  for page in 0 1; do stored_page "$path" "$page" 25 '2026-03-01' createdAt desc; done | jq -se '
    all(.[]; .code==200 and .data.total==480 and (.data.rows|length)==25) and
    .[0].data.rows[0].id=="9007199254741480" and .[1].data.rows[0].id=="9007199254741455" and
    (map(.data.rows)|add|map(.id)|unique|length)==50'
  stored_page "$path" 20 25 '' id desc | jq -e '.code==200 and .data.total==480 and (.data.rows|length)==0'
  stored_page "$path" 0 10 'NEEDLE%_' id desc | jq -e '.code==200 and .data.total==1 and .data.rows[0].id=="9007199254741480"'
  stored_page "$path" 0 101 '' id desc | jq -e '.code==501'
  stored_page "$path" 0 10 '' updatedAt desc | jq -e '.code==501'
  [[ "$(curl --noproxy '*' -sS -o /dev/null -w '%{http_code}' "${reader[@]}" "$base/admin/$path?page=0&size=10")" = 403 ]]
  curl --noproxy '*' -fsS "$base/admin/$path?page=0&size=10" | jq -e '.code!=200'
done
stored_page get_addr_page 0 10 'fixture-reference-339' id desc | jq -e '.code==200 and .data.total==1 and .data.rows[0].walletCode=="fixture-reference-339"'
stored_page get_addr_page 0 10 '自动归集' id desc | jq -e '.code==200 and .data.total==240 and all(.data.rows[]; .autoCollect==1)'
stored_page get_addr_page 0 10 '不自动归集' id desc | jq -e '.code==200 and .data.total==240 and all(.data.rows[]; .autoCollect==0)'
stored_page get_withdraw_page 0 10 '42.250000000000000001' id desc | jq -e '.code==200 and .data.total==1 and .data.rows[0].amount=="42.250000000000000001"'
stored_page get_withdraw_page 0 10 '归集' id desc | jq -e '.code==200 and .data.total==160 and all(.data.rows[]; .withdrawType==200)'
stored_page get_withdraw_page 0 3 '' amount asc | jq -e '.code==200 and .data.rows[0].id=="9007199254741479" and .data.rows[0].amount=="2.000000000000000000" and .data.rows[1].id=="9007199254741478"'
for path in get_addr_list get_withdraw_list; do
  curl --noproxy '*' -fsS "${other[@]}" "$base/admin/$path" | jq -e '.code==200 and (.data|length)==480'
done
stored_unchanged=$("${compose[@]}" exec -T mysql sh -ec 'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql -u "$MYSQL_USER" "$MYSQL_DATABASE" -N -s' <<SQL
SELECT CONCAT((SELECT COUNT(*) FROM address WHERE chain_type='ADMIN_ADDRESS_PAGE_FIXTURE' AND auto_collect=0),':',(SELECT COUNT(*) FROM address WHERE chain_type='ADMIN_ADDRESS_PAGE_FIXTURE' AND auto_collect=1),':',(SELECT COUNT(*) FROM withdraw WHERE chain_type='ADMIN_WITHDRAW_PAGE_FIXTURE' AND withdraw_type=100),':',(SELECT COUNT(*) FROM withdraw WHERE chain_type='ADMIN_WITHDRAW_PAGE_FIXTURE' AND withdraw_type=200),':',(SELECT COUNT(*) FROM withdraw WHERE chain_type='ADMIN_WITHDRAW_PAGE_FIXTURE' AND withdraw_type=300));
DELETE FROM address WHERE chain_type='ADMIN_ADDRESS_PAGE_FIXTURE';
DELETE FROM withdraw WHERE chain_type='ADMIN_WITHDRAW_PAGE_FIXTURE';
SQL
)
[[ "$stored_unchanged" = '240:240:160:160:160' ]]
echo 'MySQL 8.4: admin address and withdrawal pages preserve 480 rows each, stable bounded pages, exact ID/decimal, global search, numeric sort, permissions and stored state; legacy arrays remain full.'
# Test write-only configuration with synthetic non-resolving endpoints only.
rpc_fixture_old='https://fixture-userinfo:fixture-not-a-secret@rpc.invalid/fixture-opaque-path?key=fixture-query'
rpc_fixture_new='https://fixture-other.invalid/fixture-opaque-replacement'
"${compose[@]}" exec -T mysql sh -ec 'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql -u "$MYSQL_USER" "$MYSQL_DATABASE"' <<SQL
INSERT INTO wallet_rpc_config (chain,rpc_url,rpc_username,rpc_password,rpc_api_key) VALUES
 ('REDACTION_FIXTURE','$rpc_fixture_old','fixture-display-user','synthetic-password','synthetic-api-key');
INSERT INTO wallet_admin_audit_log (action,target_key,after_value,operator) VALUES ('UPDATE_RPC_CONFIG','REDACTION_FIXTURE','$rpc_fixture_old','18');
INSERT INTO config (config_key,config_value,description) VALUES ('REDACTION_FIXTURE_RPC_URL','$rpc_fixture_old','fixture');
SQL
curl --noproxy '*' -fsS "${other[@]}" "$base/admin/config/rpc" | jq -e '.data.REDACTION_FIXTURE == "****"'
curl --noproxy '*' -fsS "${other[@]}" "$base/admin/config/rpc/REDACTION_FIXTURE" | jq -e '
  .code == 200 and .data.rpcUrl == "****" and .data.rpcUsername == "****" and
  .data.rpcPassword == "****" and .data.rpcApiKey == "****"'
rpc_update() {
  curl --noproxy '*' -fsS -G -X PUT "${other[@]}" --data-urlencode 'chain=REDACTION_FIXTURE' --data-urlencode "rpcUrl=$1" "$base/admin/config/rpc"
}
rpc_update "$rpc_fixture_new" | jq -e '.code == 200'
rpc_update '****' | jq -e '.code == 501'
curl --noproxy '*' -fsS "${other[@]}" "$audit" | jq -e '(.data|map(select(.action=="UPDATE_RPC_CONFIG" and .key=="REDACTION_FIXTURE") | .value)) == ["****","****"]'
legacy_id=$(curl --noproxy '*' -fsS "${other[@]}" "$base/admin/get_sys_config_list" | jq -er '.data[] | select(.configKey == "REDACTION_FIXTURE_RPC_URL" and .configValue == "****") | .id')
[[ "$legacy_id" =~ ^[0-9]+$ ]]
legacy_edit() {
  curl --noproxy '*' -fsS -X POST "${other[@]}" --data-urlencode "id=$legacy_id" --data-urlencode "configValue=$1" --data-urlencode 'description=fixture-metadata-edit' "$base/admin/edit_config"
}
legacy_edit '****' | jq -e '.code == 200'
"${compose[@]}" exec -T mysql sh -ec 'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql -u "$MYSQL_USER" "$MYSQL_DATABASE"' <<SQL
INSERT INTO wallet_security_config (id,allow_update_rpc_by_admin) VALUES (93,false);
SQL
rpc_update "$rpc_fixture_old" | jq -e '.code == 501'
legacy_edit "$rpc_fixture_new" | jq -e '.code == 501'
curl --noproxy '*' -fsS -X POST "${other[@]}" --data-urlencode "id=$legacy_id" "$base/admin/del_config" | jq -e '.code == 501'
legacy_edit '****' | jq -e '.code == 200'
[[ "$(curl --noproxy '*' -sS -o /dev/null -w '%{http_code}' "${reader[@]}" "$base/admin/config/rpc/REDACTION_FIXTURE")" = 403 ]]
redaction_state=$("${compose[@]}" exec -T mysql sh -ec 'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql -u "$MYSQL_USER" "$MYSQL_DATABASE" -N -s' <<SQL
SELECT CONCAT((SELECT rpc_url FROM wallet_rpc_config WHERE chain='REDACTION_FIXTURE'),'|',(SELECT config_value FROM config WHERE id=$legacy_id),'|',(SELECT after_value FROM wallet_admin_audit_log WHERE target_key='REDACTION_FIXTURE' ORDER BY id DESC LIMIT 1));
DELETE FROM wallet_security_config WHERE id=93;
DELETE FROM wallet_rpc_config WHERE chain='REDACTION_FIXTURE';
DELETE FROM wallet_admin_audit_log WHERE target_key='REDACTION_FIXTURE';
DELETE FROM config WHERE id=$legacy_id;
SQL
)
[[ "$redaction_state" = "$rpc_fixture_new|$rpc_fixture_old|****" ]]
echo 'MySQL 8.4: full endpoint redaction, historical/new audit masking, legacy editor value retention, existing RPC update policy and role restrictions passed.'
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
