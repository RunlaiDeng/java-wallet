#!/usr/bin/env bash
set -euo pipefail
umask 077
# Uses only the CI-owned, disposable MySQL container created by the ACK smoke.
test "${GITHUB_ACTIONS:-}" = true
[[ "${GITHUB_RUN_ID:-}" =~ ^[0-9]+$ ]]
test_env=.wallet-candidate/smoke.env
compose=(docker compose --env-file "$test_env" --project-name "wallet-ack-$GITHUB_RUN_ID" -f .github/ci/deposit-ack.compose.yml)
fixture=.wallet-candidate/config-recovery-ci
mkdir -p "$fixture"
jar=build/libs/java-wallet-3.0.0-dev.jar
test -s "$jar"
dbpw="$(sed -n 's/^DB_PASSWORD=//p' "$test_env")"
test -n "$dbpw"
staging="wallet_seed_twoprocess_${GITHUB_RUN_ID}"
crash="wallet_seed_crash_${GITHUB_RUN_ID}"
expected=$(grep -Ec '^    [A-Z][A-Z0-9_]*\(' src/main/kotlin/com/wallet/biz/dict/SysConfigKey.kt)
[[ "$expected" -gt 0 ]]
operator=(-H 'access_token: isolated-config-bootstrap-operator')
children=()
cleanup() {
  for pid in "${children[@]}"; do kill "$pid" 2>/dev/null || :; done
  for pid in "${children[@]}"; do wait "$pid" 2>/dev/null || :; done
}
trap cleanup EXIT
sql() {
  "${compose[@]}" exec -T mysql sh -ec 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -u root -N -s "$@"' _ "$@"
}
for schema in "$staging" "$crash"; do
  sql <<SQL
CREATE DATABASE \`$schema\`;
GRANT ALL PRIVILEGES ON \`$schema\`.* TO 'wallet'@'%';
SQL
  sql "$schema" < db/wallet_db.sql
  sql "$schema" <<'SQL'
INSERT INTO white(ip) VALUES ('127.0.0.1');
INSERT INTO user(id,name,access_token) VALUES (21,'config-fixture-admin','isolated-config-bootstrap-operator');
SQL
done
# Existing values must not be overwritten, and a nullable legacy value is a
# stored row, not a missing key. The unknown row must survive unchanged.
sql "$staging" <<'SQL'
INSERT INTO config(config_key,config_value) VALUES ('LOG_LEVEL','7'),('ETH_SCAN_BACK',NULL),('FIXTURE_CUSTOM', 'fixture-value');
DELIMITER $$
CREATE TRIGGER fixture_seed_delay BEFORE INSERT ON config FOR EACH ROW BEGIN
 IF NEW.config_key='HSM_URL' THEN DO SLEEP(8); END IF;
END$$
DELIMITER ;
SQL
start_app() {
  local schema=$1 port=$2 name=$3
  DB_URL="jdbc:mysql://127.0.0.1:13306/$schema?allowPublicKeyRetrieval=true&useSSL=false" \
    DB_USERNAME=wallet DB_PASSWORD="$dbpw" DB_POOL_MAX=5 DB_POOL_MIN=1 \
    SERVER_PORT="$port" SERVER_ADDRESS=127.0.0.1 \
    WALLET_SCHEDULER_ENABLED=false WALLET_KEYSTORE_ENABLED=false WALLET_WITHDRAW_ENABLED=false \
    WALLET_KEY_EXPORT_ENABLED=false WALLET_AUTO_CREATE_HOT_ADDRESSES=false \
    java -Xms128m -Xmx384m -jar "$jar" > "$fixture/$name.log" 2>&1 &
  last_pid=$!
  children+=("$last_pid")
}
ready() {
  local port=$1
  for _ in {1..100}; do
    if curl --noproxy '*' --silent --fail --max-time 2 "http://127.0.0.1:$port/actuator/health" 2>/dev/null | jq -e '.status == "UP"' >/dev/null; then return 0; fi
    sleep 1
  done
  return 1
}
read_configs() {
  curl --noproxy '*' -fsS "${operator[@]}" "http://127.0.0.1:$1/admin/get_sys_config_list"
}
problems=0
start_app "$staging" 18081 first; first_pid=$last_pid
start_app "$staging" 18082 second; second_pid=$last_pid
ready 18081; ready 18082
actual=$(sql "$staging" -e 'SELECT CONCAT(COUNT(*), ":", COUNT(DISTINCT config_key)) FROM config;')
existing=$(sql "$staging" -e "SELECT CONCAT((SELECT COUNT(*) FROM config WHERE config_key='LOG_LEVEL' AND config_value='7'), ':', (SELECT COUNT(*) FROM config WHERE config_key='ETH_SCAN_BACK' AND config_value IS NULL), ':', (SELECT COUNT(*) FROM config WHERE config_key='ETH_SCAN_BACK'), ':', (SELECT COUNT(*) FROM config WHERE config_key='FIXTURE_CUSTOM' AND config_value='fixture-value'));")
echo "Config bootstrap shared MySQL count total:distinct=$actual; expected $((expected+1)):$((expected+1)); existing log:null:null-all:custom=$existing; expected 1:1:1:1"
if [[ "$actual" != "$((expected+1)):$((expected+1))" || "$existing" != '1:1:1:1' ]]; then
  echo 'FAIL: simultaneous healthy wallet JVMs produced duplicate defaults or altered existing config identity.'
  sql "$staging" -e 'SELECT config_key,COUNT(*) FROM config GROUP BY config_key HAVING COUNT(*)>1 ORDER BY config_key;'
  problems=$((problems+1))
fi
for port in 18081 18082; do
  if ! read_configs "$port" | jq -e --argjson expected "$((expected+1))" '
    .code == 200 and (.data|length) == $expected and (.data|map(.configKey)|unique|length) == $expected and
    (.data | map(select(.configKey=="LOG_LEVEL" and .configValue=="7")) | length) == 1 and
    (.data | map(select(.configKey=="ETH_SCAN_BACK" and .configValue==null)) | length) == 1' >/dev/null; then
    echo "FAIL: authenticated configuration read on port $port was inconsistent with the unique default set."
    problems=$((problems+1))
  fi
done
kill "$first_pid" "$second_pid" 2>/dev/null || :
wait "$first_pid" 2>/dev/null || :; wait "$second_pid" 2>/dev/null || :
children=()
# Delay an insertion after several defaults have been attempted. Killing only
# the isolated application PID at this observed DB barrier must not retain a
# partially committed default set. Restart a new JVM on the same database.
sql "$crash" <<'SQL'
DELIMITER $$
CREATE TRIGGER fixture_seed_crash BEFORE INSERT ON config FOR EACH ROW BEGIN
 IF NEW.config_key='ETH_GAS_LEVEL' THEN DO SLEEP(25); END IF;
END$$
DELIMITER ;
SQL
start_app "$crash" 18083 interrupted; interrupted_pid=$last_pid
barrier=false
for _ in {1..100}; do
  asleep=$(sql -e "SELECT COUNT(*) FROM information_schema.PROCESSLIST WHERE DB='$crash' AND STATE='User sleep';")
  if [[ "$asleep" -gt 0 ]]; then barrier=true; break; fi
  kill -0 "$interrupted_pid" 2>/dev/null || break
  sleep 1
done
if [[ "$barrier" != true ]]; then echo 'FAIL: did not observe a real database-side startup insert barrier.'; exit 1; fi
kill -KILL "$interrupted_pid"
wait "$interrupted_pid" 2>/dev/null || :
children=()
# DDL waits for the killed connection's active statement/transaction to end.
sql "$crash" -e 'SET SESSION lock_wait_timeout=40; DROP TRIGGER fixture_seed_crash;'
partial=$(sql "$crash" -e 'SELECT COUNT(*) FROM config;')
echo "Abruptly interrupted initialization persisted $partial default rows before restart; expected 0."
if [[ "$partial" != 0 ]]; then
  echo 'FAIL: startup death left a partial default configuration transaction.'
  problems=$((problems+1))
fi
start_app "$crash" 18083 recovered
ready 18083
recovered=$(sql "$crash" -e 'SELECT CONCAT(COUNT(*), ":", COUNT(DISTINCT config_key)) FROM config;')
echo "Recovered JVM shared MySQL total:distinct=$recovered; expected $expected:$expected."
if [[ "$recovered" != "$expected:$expected" ]] || ! read_configs 18083 | jq -e --argjson expected "$expected" '.code==200 and (.data|length)==$expected' >/dev/null; then
  echo 'FAIL: recovery did not yield exactly one complete default set.'
  problems=$((problems+1))
fi
if [[ "$problems" -ne 0 ]]; then echo "Configuration initialization/recovery failures: $problems"; exit 1; fi
echo 'MySQL: two independent compiled wallet JVMs share one unique default set, retained existing values, and recovered after observed interrupted initialization without partial commits.'
