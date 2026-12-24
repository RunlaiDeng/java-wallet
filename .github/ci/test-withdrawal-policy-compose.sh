#!/usr/bin/env bash
set -euo pipefail
test "${GITHUB_ACTIONS:-}" = true
[[ "${GITHUB_RUN_ID:-}" =~ ^[0-9]+$ ]]
compose=(docker compose --env-file .wallet-candidate/smoke.env --project-name "wallet-ack-$GITHUB_RUN_ID"
         -f .github/ci/deposit-ack.compose.yml)
base=http://127.0.0.1:18080
policy="$base/admin/config/withdraw?chain=ETHEREUM&withdrawEnabled=true&manualReviewEnabled=false&maxAutoWithdrawAmount=1.000000000000000001"
send="$base/wallet/v1/send?chain=ETHEREUM&from=synthetic-missing&to=synthetic-recipient"
authenticated=(-H 'access_token: isolated-fixture-other')
admin=(-H 'access_token: isolated-fixture-withdraw-admin')
curl --noproxy '*' -fsS -X POST "${authenticated[@]}" "$send&amount=1" | jq -e '.code == 501'
"${compose[@]}" exec -T mysql sh -ec 'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql -u "$MYSQL_USER" "$MYSQL_DATABASE"' <<'SQL'
INSERT INTO user (id, name, access_token) VALUES (19, 'ci-withdraw-admin', 'isolated-fixture-withdraw-admin');
SQL
# Only in the dedicated CI app, enable the request-entry switch for simulated
# policy checks. No addresses, signer, keystore, scheduler or external RPC.
WALLET_POLICY_SMOKE_WITHDRAW_ENABLED=true WALLET_POLICY_SMOKE_ADMIN_IDS=19 \
  "${compose[@]}" up -d --force-recreate --no-deps app
curl --noproxy '*' -fsS --retry 30 --retry-all-errors --retry-delay 2 "$base/actuator/health" | jq -e '.status == "UP"'
curl --noproxy '*' -fsS -X PUT "${authenticated[@]}" "$policy&dailyWithdrawLimit=0" | jq -e '.code == 522'
curl --noproxy '*' -fsS -X PUT "${admin[@]}" "$policy&dailyWithdrawLimit=10" | jq -e '.code == 200'
curl --noproxy '*' -fsS -X POST "${authenticated[@]}" "$send&amount=1" | jq -e '.code == 521'
curl --noproxy '*' -fsS -X PUT "${admin[@]}" "$policy&dailyWithdrawLimit=0" | jq -e '.code == 200'
curl --noproxy '*' -fsS -X POST "${authenticated[@]}" "$send&amount=1.000000000000000002" | jq -e '.code == 521'
curl --noproxy '*' -fsS -X POST "${authenticated[@]}" "$send&amount=1.000000000000000001" | jq -e '.code == 505'
curl --noproxy '*' -fsS -X POST "${authenticated[@]}" "$send&amount=1&symbol=FIXTURE" | jq -e '.code == 521'
curl --noproxy '*' -fsS -X POST "${authenticated[@]}" "$send&amount=1&data=0x12" | jq -e '.code == 521'
"${compose[@]}" exec -T mysql sh -ec 'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql -u "$MYSQL_USER" "$MYSQL_DATABASE" --batch --skip-column-names' <<'SQL' | grep -Fx '19'
SELECT operator FROM wallet_admin_audit_log WHERE action='UPDATE_WITHDRAW_CONFIG' ORDER BY id DESC LIMIT 1;
SQL
echo 'MySQL withdrawal policy: baseline off, unauthorized write blocked, daily limit fail-closed, exact native cap, and authenticated audit actor.'
# A permissive global and per-chain policy must never reactivate the removed fork paths.
fork_rows() {
  "${compose[@]}" exec -T mysql sh -ec 'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql -u "$MYSQL_USER" "$MYSQL_DATABASE" --batch --skip-column-names' <<'SQL'
SELECT COUNT(*) FROM withdraw WHERE chain_type IN ('BITCOINCASH','BITCOINSV');
SELECT COUNT(*) FROM wait_collect WHERE chain_type IN ('BITCOINCASH','BITCOINSV');
SQL
}
before_fork_rows=$(fork_rows)
for fork in BITCOINCASH BITCOINSV; do
  fork_send="$base/wallet/v1/send?chain=$fork&amount=1&to=synthetic-fork-destination"
  curl --noproxy '*' -fsS -X POST "${authenticated[@]}" "$fork_send&from=synthetic-fork-source" |
    jq -e '.code == 521 and (.msg | contains("BCH/BSV") and contains("disabled"))'
  curl --noproxy '*' -fsS -X PUT "${admin[@]}" "$base/admin/config/chains?chain=$fork&enabled=true&depositScanEnabled=false&withdrawEnabled=true&confirmations=6&startBlock=0&currentBlock=0&scanBatchSize=25&scanIntervalMs=2500" |
    jq -e '.code == 200'
  curl --noproxy '*' -fsS -X PUT "${admin[@]}" "$base/admin/config/withdraw?chain=$fork&withdrawEnabled=true&manualReviewEnabled=false&maxAutoWithdrawAmount=0&dailyWithdrawLimit=0" |
    jq -e '.code == 200'
  for sender in "" "&from=synthetic-fork-source"; do
    curl --noproxy '*' -fsS -X POST "${authenticated[@]}" "$fork_send$sender" |
      jq -e '.code == 521 and (.msg | contains("BCH/BSV") and contains("disabled")) and .data==""'
  done
done
test "$(fork_rows)" = "$before_fork_rows"
echo 'MySQL fork safety: both BCH/BSV hard-blocked before outbound even with permissive persisted policies and global switch; withdrawal and collection rows unchanged.'


# Explicitly enabled mode cannot start without the optional InnoDB schema.
WALLET_POLICY_SMOKE_WITHDRAW_ENABLED=true WALLET_POLICY_SMOKE_ADMIN_IDS=19 WALLET_POLICY_SMOKE_DURABLE_EVM=true \
  "${compose[@]}" up -d --force-recreate --no-deps app
app_id=$("${compose[@]}" ps -aq app)
test -n "$app_id"
for _ in $(seq 1 40); do
  [ "$(docker inspect -f '{{.State.Status}}' "$app_id")" = exited ] && break
  sleep 1
done
test "$(docker inspect -f '{{.State.Status}}' "$app_id")" = exited
docker logs "$app_id" 2>&1 | grep 'Durable EVM mode requires all five optional InnoDB wallet tables'
cat db/migrations/{2026-12-22-outbound-ledger,2026-12-22-outbound-daily-budget,2026-12-22-evm-outbound-lane}.sql |
  "${compose[@]}" exec -T mysql sh -ec 'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql -u "$MYSQL_USER" "$MYSQL_DATABASE"'
WALLET_POLICY_SMOKE_WITHDRAW_ENABLED=true WALLET_POLICY_SMOKE_ADMIN_IDS=19 WALLET_POLICY_SMOKE_DURABLE_EVM=true \
  "${compose[@]}" up -d --force-recreate --no-deps app
curl --noproxy '*' -fsS --retry 30 --retry-all-errors --retry-delay 2 "$base/actuator/health" | jq -e '.status == "UP"'
curl --noproxy '*' -fsS -X PUT "${admin[@]}" "$policy&dailyWithdrawLimit=10" | jq -e '.code == 200'
curl --noproxy '*' -fsS -X POST "${authenticated[@]}" "$send&amount=1&gas=1" | jq -e '.code == 501'
curl --noproxy '*' -fsS -X POST "${authenticated[@]}" -H 'Idempotency-Key: fixture-split,other' "$send&amount=1&gas=1" | jq -e '.code == 501'
curl --noproxy '*' -fsS -X POST "${authenticated[@]}" -H 'Idempotency-Key: fixture-v1' "$send&amount=1&gas=1" | jq -e '.code == 505'
curl --noproxy '*' -fsS -X POST "${authenticated[@]}" -H 'Idempotency-Key: fixture-v1' "$send&amount=1&gas=1&symbol=FIXTURE" | jq -e '.code == 521'
# Synthetic receipt for the real authenticated read path; no signer or node involved.
"${compose[@]}" exec -T mysql sh -ec 'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql -u "$MYSQL_USER" "$MYSQL_DATABASE"' <<'SQL'
INSERT INTO wallet_outbound_intent (intent_id, actor_scope, network_ref, idempotency_key, purpose, fingerprint, phase, tx_ref)
VALUES ('00000000-0000-4000-8000-000000000018','operator:18','eip155:1','fixture-inspect','WITHDRAW',
        UNHEX(REPEAT('00',32)), 'UNKNOWN', REPEAT('31',32));
SQL
curl --noproxy '*' -fsS "${authenticated[@]}" -H 'Idempotency-Key: fixture-inspect' "$base/wallet/v1/send_status" |
  jq -e '.code == 200 and .data.phase == "UNKNOWN" and .data.transactionHash == ("0x" + ("31" * 32))'
curl --noproxy '*' -fsS "${admin[@]}" -H 'Idempotency-Key: fixture-inspect' "$base/wallet/v1/send_status" |
  jq -e '.code == 501 and .msg == "No durable EVM intent found"'
echo 'Durable EVM startup: unavailable schema refuses startup; installed schema requires explicit identity, native daily budget scope, and actor-scoped state reads.'
