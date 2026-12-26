# Java Wallet

[中文说明](README_CN.md)

A single Spring Boot service for the existing wallet APIs, blockchain RPC adapters, deposit tracking, withdrawals, and scheduled sweeps. This repository is not a managed custody product and has not been certified for production or funded wallets. An adapter or token record does not establish that a chain is operational.

This development snapshot uses a checksum-pinned Tokencore CI build, not a released version. See [explicit deposit ACK and candidate setup](docs/DEPOSIT_DELIVERY.md).

## Review transactions and addresses

Sign in with an existing operator account. Open **交易核对** at
[`/wallet-review.html`](src/main/resources/static/wallet-review.html) for
EVM transfers, approvals, NFTs, Permit2 and execution fee caps. Open
**收款地址核对** at [`/receive-review.html`](src/main/resources/static/receive-review.html)
for nine address families, routing fields, full-text comparison and local
QR generation. The pages send public inputs to this Wallet server. Never
submit keys, seed phrases or private signed permits.

The [HTTP contract and operating limits](docs/WALLET_REVIEW.md) cover the
two offline checks and the separately enabled, block-pinned EVM simulation.
None of these paths authorize, create or submit a withdrawal.

## Start locally

Install JDK 21 and Docker with Compose v2. In a **fresh local checkout**:

```sh
./scripts/prepare-tokencore-candidate.sh  # JDK 21; builds the pinned, SHA-verified core
umask 077
printf 'MYSQL_ROOT_PASSWORD=%s\nDB_PASSWORD=%s\n' "$(openssl rand -hex 24)" "$(openssl rand -hex 24)" > .env
docker compose up -d --build
curl --fail http://127.0.0.1:8080/actuator/health
```

The database is private to Compose. The wallet is bound to host loopback. After it is ready, browse [Swagger UI](http://127.0.0.1:8080/swagger-ui/index.html) or [OpenAPI JSON](http://127.0.0.1:8080/v3/api-docs). This starts an unconfigured local instance, not a test-chain payment: no operator account, loaded keystore, chain scan, withdrawal, or sweep is enabled by default. The MySQL initializer runs only when the data volume is created; do not delete existing data to apply a schema change.

```sh
docker compose logs --tail=100 app
docker compose down  # preserves the MySQL volume
```

## Build and test

Use a **full JDK 21**. The Gradle wrapper pins Gradle 8.14.9 with its published distribution SHA-256. Build and test before running the jar.

```sh
./scripts/prepare-tokencore-candidate.sh
./gradlew --no-daemon clean check bootJar
```

The HTTP smoke test uses a disposable SQL database, no keystore, and disabled background jobs. CI also defines a fresh MySQL/Compose smoke test. No test sends funds or opens a production RPC. Dependencies come from Maven Central and the verified Tokencore Maven candidate. There is no JitPack or unverified development-checkout substitution.

## Configure an existing installation

1. Back up the database and keystore **separately** and stage the upgrade on a copy. Use a non-root DB account and set `DB_URL`, `DB_USERNAME`, and `DB_PASSWORD`. For an empty database, select it then import `db/wallet_db.sql`; the file creates tables without dropping or seeding existing ones.
2. If the existing `wallet_chain_config` table has no `signing_backend` column, review and apply `db/002_wallet_chain_signing_backend.sql` once. Do not replay the old 2020 dump: it contained sample data that must not be reused. The service now checks schema at startup and does not migrate an existing database automatically.
3. Existing login and `access_token` clients retain the JSON response envelope. Rotate any legacy demo tokens/passwords and RPC credentials. The server uses the container's remote address, not client-supplied forwarding headers; use a trusted ingress with an explicitly scoped allowlist. Cross-origin requests need exact origins in `wallet.cors.allowed-origins` (for example use `WALLET_CORS_ALLOWED_ORIGINS` with a comma-separated list). Keep management and API docs on a private interface; set `WALLET_API_DOCS_ENABLED=false` where unnecessary.
4. For a fresh operator, generate a unique access token with a secret manager. Get a password hash interactively with `java -jar build/libs/java-wallet-3.0.0-dev.jar --hash-operator-password`, then securely provision `user(name,password,access_token)` and `white(ip)` in your own database with bound parameters. A successful existing legacy login upgrades its password hash. Fresh schema contains **no default account or allowlist**.
5. Only in an isolated, reviewed wallet setup, set `WALLET_KEYSTORE_ENABLED=true` with `KEYSTORE_DIR` and a non-empty `WALLET_KEYSTORE_PASSWORD`. Enable `WALLET_SCHEDULER_ENABLED`, `WALLET_WITHDRAW_ENABLED`, or `WALLET_AUTO_CREATE_HOT_ADDRESSES` only where required. Scheduler category settings still come from the DB; interval changes require a restart. Do not enable `WALLET_KEY_EXPORT_ENABLED` as a prerequisite for signing. It controls API key export, not internal key usage. In normal operation leave it off. BCH/BSV legacy withdrawals and sweeps are independently hard-blocked even if global/per-chain switches are enabled; only the verified public scan/UTXO and watch-only address-import paths remain available. See [migration gates](docs/BCH_3_0_MIGRATION.md).
6. For `EXTERNAL` signing use a trusted, isolated signer and configure its URL and timeouts. DB/config/read errors do not silently switch signers. Explicit signer fallback is disabled unless `EXTERNAL_SIGNER_ALLOW_LOCAL_FALLBACK=true`.

The authenticated `GET /block_chain/v1/get_chain_capabilities` inventory
lists declared backend routes and the per-chain token catalog separately.
It performs no network or production readiness check; see
[route inventory](docs/MODERNIZATION.md#wallet-route-inventory-and-token-catalog).
The authenticated `GET /admin/monitoring/chain-sync` endpoint includes
[chain-sync stage timing and error counts](docs/MODERNIZATION.md#chain-synchronization-failure-isolation)
when synchronization is active. A metric is not a settlement check.

The original REST routes, entity names and public data envelope are retained. Unsafe legacy defaults, including open CORS, seeded credentials and background processing on startup, are intentionally not retained. See [migration notes](docs/MODERNIZATION.md) and the [3.0 delivery gates](docs/3_0_DELIVERY_GATES.md) for verification limits. The project is available under [MIT](LICENSE).
