# Deposit delivery, v2 candidate

This branch is **3.0.0-dev**, not a release. Candidate CI rebuilds Tokencore from
pinned source and checks that the resulting bytes exactly match the publicly
visible [Tokencore CI candidate](https://github.com/RunlaiDeng/tokencore/actions/runs/51144185011)
for commit `833208a7b8e123fb147cbaa038e6b8611b3ec5be`. The Maven ZIP and each
of its three module JAR/POM pairs are pinned before loading; only the core
module is linked into the wallet. The build uses no JitPack. Nothing here signs,
broadcasts, or changes the status of a blockchain transaction.

## Candidate build

Use JDK 21. For the normal local path, run
`./scripts/prepare-tokencore-candidate.sh` once; it independently rebuilds from
pinned public source and verifies the exact bytes. Then run
`./gradlew clean check bootJar` or start Compose.

Alternatively, download the indicated CI artifact, extract its
`tokencore-3.0.0-maven.zip` locally, and verify SHA-256
`98a989e51fb3fda0121188a6c76dc1299de6a0735a0cb427db329e0224d2a87f`. Then:

```sh
./gradlew -PtokencoreCandidateZip=/absolute/path/to/tokencore-3.0.0-maven.zip clean check bootJar
```

The candidate package cannot be selected by an unverified default. A local
Compose build expects the same verified ZIP at
`.wallet-candidate/tokencore-3.0.0-maven.zip`, which is not committed. If the CI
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
