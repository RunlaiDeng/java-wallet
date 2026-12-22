# Deposit delivery, v2 candidate

This branch is **3.0.0-dev**, not a release. Candidate CI rebuilds Tokencore from
pinned source and checks that the resulting bytes exactly match the publicly
visible [Tokencore CI candidate](https://github.com/RunlaiDeng/tokencore/actions/runs/51148742193)
for commit `4463e83885e8a435bb912c9cf2f6fbc40e06b4cd`. The Maven ZIP and each
of its three module JAR/POM pairs are pinned before loading; only the core
module is linked into the wallet. Solana HD and ATA fixtures verify the SDK
on the wallet classpath only; **Solana is not enabled in wallet endpoints**.
The build uses no JitPack. Nothing in the deposit protocol signs,
broadcasts, or changes the status of a blockchain transaction.

## Candidate build

Use JDK 21. For the normal local path, run
`./scripts/prepare-tokencore-candidate.sh` once; it independently rebuilds from
pinned public source and verifies the exact bytes. Then run
`./gradlew clean check bootJar` or start Compose.

Alternatively, download the indicated CI artifact, extract its
`tokencore-3.0.0-rc.12-maven.zip` locally, and verify SHA-256
`ff756c16554edf3ac418d3f7e24fff5b4593ad46ed3dfc2ae86e3cd434600cf3`. Then:

```sh
./gradlew -PtokencoreCandidateZip=/absolute/path/to/tokencore-3.0.0-rc.12-maven.zip clean check bootJar
```

The candidate package cannot be selected by an unverified default. A local
Compose build expects the same verified ZIP at
`.wallet-candidate/tokencore-candidate-maven.zip`, which is not committed. If the CI
artifact expires, reproduce `releaseBundle` from the exact commit and check
the same ZIP digest; never substitute another core without revalidation.

## Opt in

1. Provision a dedicated existing operator with its own token and network
   allowlist. In ACK mode this identity is restricted to the new feed; it may
   not use protected legacy wallet, admin, or signer routes. Keep keystore and
   withdrawal disabled for an installation that only serves the deposit feed.
   The legacy authentication model is not otherwise a general role system.
2. Stop legacy deposit consumers and finish any in-flight v1/webhook deliveries.
   Then set `WALLET_DEPOSIT_CONSUMER_ID` to the deposit reader's
   existing operator database ID consistently across **all** instances.
   A positive ID enables the v2 feed and disables conflicting legacy v1
   destructive reads and scheduler webhook/queue delivery. Scanner protocol
   and deduplication behavior are unchanged; confirmation updates only change the
   confirmation field and cannot overwrite an ACK. Old marked-as-delivered rows are not replayed automatically.
   Zero (the default) preserves prior behavior and keeps v2 disabled.
3. Existing MySQL deployments can add the optional
   [pending-feed index](../db/migrations/2026-12-22-deposit-pending-index.sql)
   separately after checking their schema. ACK uses the existing delivery field;
   it requires no migration of financial records.

## Protocol

- `GET /wallet/v2/deposits?limit=100` lists the oldest unacknowledged rows,
  ordered by database ID, up to 250. GET does not change their status.
- Store/process the row durably in the consumer, with the **event ID** as a
  unique idempotency key. Only then call `POST /wallet/v2/deposits/{id}/ack`.
  Retrying a successful ACK returns `204` again; unknown IDs return `404`.
- IDs, amounts, and confirmation counts are strings where present (for exact
  JSON round trips). Amounts are in the stored display units, not atomic units.
  A different row with the same transaction hash is not acknowledged by ACK
  for this row. Delivery is **at least once**, not exactly once.
- This protocol does not yet change how scanners identify and deduplicate chain
  events, detect reorgs, or decide that a deposit is final. Those are separate
  gates. Do not infer finality or completeness from an acknowledged row.

The local test suite covers repeated polls, exact IDs, authenticated scope,
concurrent ACK and sibling records. The candidate workflow separately runs the
same compiled JAR against disposable MySQL 8.4 and checks explicit ACK remains
persisted across an app process restart; it contains no release or deployment.
