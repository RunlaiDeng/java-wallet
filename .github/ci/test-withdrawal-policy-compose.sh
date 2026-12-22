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
