# Modernization notes

Baseline: master `30f11be96dab6e61206c4072357ec13343433050`.

- Spring Boot [4.2.1](https://spring.io/blog/2026/12/17/spring-boot-4-2-1-available-now/), its Kotlin 2.4.21 and Jackson 3 baseline, JDK 21, and [Gradle 8.14.9](https://docs.gradle.org/8.14.9/release-notes.html). Version selection follows the Boot dependency-management BOM rather than independently bumping all Java libraries.
- [Springdoc 3](https://springdoc.org/) provides OpenAPI/Swagger for Spring Boot 4. Application JSON now uses Jackson 3. Jackson 2 may still be present transitively for the unchanged blockchain SDKs.
- Keystore, scheduler, withdrawals, automatic hot-address setup, and API key export are toggled separately. Test any existing reverse-proxy IP policy because the app no longer trusts a supplied `X-Real-IP` header.
- Startup does not provision privileged accounts, remote RPCs, webhook destinations, or import old transactions. If previously installed sample credentials or API keys from old revisions, rotate them, including any runner token recorded by the old GitLab deployment config: a new commit cannot retroactively remove sensitive data from existing clones or Git history.
- Existing service keeps established SDK / chain adapter versions so existing signing and address interfaces are not changed without chain-specific vectors. The documented build does **not** certify address ownership, custody controls, chain confirmation, webhook delivery semantics, replay safety, or exactly-once payment. Config tables alone do not prove that all of their settings are enforced by all legacy workflows.
- No live RPC, wallet credentials, tokens or funds are needed for tests. Before any funded use, verify each chain with vetted vectors and a local or testnet node, exercise crash recovery and concurrent debits, review authorization and key management, and obtain independent security review. A default local Compose boot only demonstrates development setup.

The public fee recommendation routes no longer rely on the hard-coded legacy Earn/ETH Gas Station endpoints. BTC uses the configured node's `estimatesmartfee` with 6/3/2-block targets, converted to integer sat/vB, and the Ethereum API returns the same rounded-up node `eth_gasPrice` in all three legacy fields because that RPC supplies a single quote. Without a usable quote, give the existing explicit gas/fee input or configure the optional operator-controlled Ethereum fallback. BTC forks must have a node with the relevant RPC support or supply a reviewed fee explicitly.

Use the [candidate setup](DEPOSIT_DELIVERY.md) to build the checksum-pinned Tokencore Maven bundle. The build rejects an unverified checkout or artifact. Wallet 3.0.0-dev is not a release and does not enable the new SDK chain families by default.

The legacy Java 8/CentOS docker installer and the old privileged GitLab runner config have been retired. Do not rerun them from old revisions. The GitLab and GitHub workflows verify builds; no workflow in this upgrade deploys a wallet.

External signer replies are mapped by named fields (signed bytes, transaction ID, witness ID). The old positional construction mixed these fields. The synthetic regression test does not contact a real signer.


### Chain synchronization failure isolation

When the chain synchronization job is enabled, its Ethereum, Omni, TRON, and
address-import stages retain their existing order. A stage that throws a node
or configuration error is logged with its stage name and exception type;
later stages still run in that cycle, and the failed stage is eligible again
on the next normal poll. Shutdown interruption is propagated instead of
continuing the cycle. This does not add any chains, change the scheduler
defaults, or make these stages concurrent. RPC timeouts remain necessary to
bound tasks that do not return.

The authenticated and IP-allowlisted `GET /admin/monitoring/chain-sync` scrape
includes `wallet_scheduler_sync_stage_seconds_count` and
`wallet_scheduler_sync_stage_seconds_sum` for observed stages when the job
runs. Tags are limited to `stage` (`ethereum`, `omni`, `tron`,
`address_import`) and `outcome` (`returned`, `error`, `interrupted`).
For example, alert on
`sum by (stage) (increase(wallet_scheduler_sync_stage_seconds_count{outcome="error"}[5m])) > 0`.
Absence of the series is not a healthy run: the job may be disabled or the
stage may not yet have returned. A normal return is not proof of forward block
progress, transaction settlement, or overall wallet health. These metrics are
in-process, reset on restart, and expose no exception text or RPC data. They
are not present in the general Actuator scrape.

### Atomic configuration bootstrap and restart

An application startup or legacy default-cache refresh on MySQL serializes
initialization by a named lock derived from the selected database schema.
All missing defaults are inserted on the lock-owning connection in one
transaction; the lock is released after commit or rollback. Other instances
read the completed set, including newly inserted values. This does not
require a schema migration. Local in-process H2 tests use a JVM-wide lock.
A stored `NULL` is an existing row, not a missing setting; it remains NULL
and reads as an empty legacy runtime value. Existing nonempty, empty and
unknown settings are not overwritten. Equal historical duplicates are left
unchanged rather than silently deleted. Conflicting exact known-key duplicates
fail configuration loading with the key name (not its values), so the operator
must reconcile them explicitly. Existing cache expiry and admin authorization
are unchanged; this is not transactional cross-instance propagation of all
admin writes or automatic deduplication of old databases.

Official CI starts two independent compiled wallet JVMs on the same disposable
MySQL schema, checks exact row counts and both authenticated views, then kills
an isolated startup process at an observed database insert barrier and boots
another on that schema. No partial default set may survive the interruption.
This is a startup/configuration-recovery test, not a chain or custody test.
Keep old binaries quiescent for an upgrade; an old instance does not use the
new lock. A named-lock grant or connectivity failure prevents initialization
instead of continuing with an unreliable configuration.

### Durable configuration audit

The seven configuration PUT routes (RPC, scheduler, chain, security, sweep,
withdrawal policy and fee supply) commit their configuration row and audit
entry in the same database transaction. If the audit insert cannot be
persisted, the configuration change is rolled back and the existing error
envelope reports failure. The authenticated `GET /admin/config/audit-logs`
returns at most the newest 200 durable rows by descending audit ID. No
second in-memory copy is appended, no unbounded audit history is retained
in the process, and the database limits the query. The response shape and
existing authorization checks are unchanged. This does not reconstruct
missing old entries or audit other legacy administration routes.

### Exact operator identity and legacy password migration

Database username/token comparisons may follow case-insensitive or
accent-insensitive collations. The application now treats those searches
only as candidate lookup: the exact stored name or bearer value must match
and resolve to one row. Duplicate exact names or tokens are unusable instead
of arbitrarily selecting an account. Case-distinct, uniquely stored values
remain distinct. Clients must supply one nonempty bearer token without
whitespace, commas or control characters (up to the existing 255-character
column limit). A successful login also requires that the exact token resolves
to the same operator. Existing allowlist and deposit-reader restrictions and
JSON success/error envelope remain unchanged.

The own-profile response no longer serializes the user entity's password
verifier, salt or bearer token. It supplies ID, name and the existing
timestamps only. Profile and login responses use `Cache-Control: no-store`.

The historical wallet used Commons Codec 1.16.0's empty-prefix MD5-crypt
format, which newer Commons Codec versions reject. A strictly bounded
verification-only compatibility path accepts that exact old stored format;
success still immediately upgrades the verifier to PBKDF2 and clears its
legacy salt. No new MD5 password is generated; creation remains PBKDF2.
Malformed or empty historical credentials require secure reprovisioning.
Synthetic historical vectors from the original official dependency and an
actual HTTP login/upgrade are exercised in tests. This is not a new account
provisioning, session-expiry, token-rotation or role-management system.
Operators should rotate old credentials and resolve any duplicate records
through secure provisioning.

### Write-only confidential configuration display

The authenticated RPC configuration reads and related audit responses use
`****` for any nonempty URL, username, password or API key instead of
revealing all or any part of the configured value. A URL's host, path,
userinfo or query can carry a credential; no component is considered safe
by default. New RPC audit rows store only the marker; known historical RPC
audit rows are masked on read and are not rewritten. Historical database
rows, backups and logs are not retroactively sanitized.

The legacy system configuration list also masks endpoint URLs, notification
salts and unrecognized configuration keys by default. Reviewed
non-credential settings remain readable. The response keeps the usual fields,
and a legacy editor's returned marker means keep the existing value.
Sending that marker to update a typed RPC URL is an error. Configuration
renames cannot cross the confidential/readable classification boundary.
These display routes and the audit list return `Cache-Control: no-store`.

The existing `allowUpdateRpcByAdmin=false` policy now also prevents legacy
RPC endpoint value/key changes and deletion, including the TRON HTTP API
and the configured Ethereum fee fallback. Non-value metadata edits remain
possible. The existing authentication, IP and dedicated deposit-reader
restrictions still apply; this is not a new administrator role model,
database encryption, request-transport secrecy or complete audit-history
cleanup. Review any historical credential exposure and rotate affected
credentials when appropriate.

### Bounded administrator deposit history

The original `deposit.html` administration table now requests the authenticated
`GET /admin/get_transaction_page` endpoint in server-side pagination mode, not
the entire deposit table. The existing response envelope contains a `data`
object with `total` (filtered database count), `rows`, zero-based `page`, and
`size`. The default is 25 rows, newest ID first; supported sizes are 1–100,
and supported sort fields are `id`, `createdAt`, `chainType` and
`tokenSymbol` (`asc`/`desc`). Equal sort values use descending ID as the
stable tie break. Invalid bounds, sort and search options return parameter
error `501` rather than silently truncating. Counts and page queries use one
read-only repeatable-read transaction. Offset pages are not a cross-request
snapshot when deposits are concurrently added or modified.

Search applies a case-insensitive literal substring of up to 128 characters
across the full stored history (hash, recipient, chain, token, ID, amount,
stored date). It may still scan database rows; only the requested rows are
returned/materialized. IDs and decimal amounts are exact strings for browser
precision. The table keeps page navigation, sortable columns, column selection,
refresh, and search; data cells are escaped and network/parameter errors are
shown rather than silently interpreted as empty history. It is read-only, uses
the same administrator token/IP policy, and never marks deposits delivered,
changes chain state, or contacts an RPC. The legacy
`GET /admin/get_transaction_list` array is unchanged for existing clients,
explicitly deprecated for large histories.

There is an opt-in real-browser regression on a disposable H2 wallet instance:
with Node.js, the Playwright package (development only; e.g. version 1.62.1),
and Chromium installed, run `./gradlew verifyAdminDepositBrowser` after the
pinned candidate preparation. `NODE_PATH` may point at the development
`node_modules` directory; `CHROMIUM_EXECUTABLE` may select an existing browser
binary. The fixture tests all three administration history pages: actual rendered
pagination/navigation, global literal and status search, exact values, safe
display, and error/recovery without calling legacy arrays, wallet operations,
or contacting external fonts/services. Node/Playwright
are not required by the production JAR or the normal JVM build. The normal
CI also verifies SQL pagination and genuine MySQL compiled-JAR requests with
hundreds of synthetic records.

### Bounded administrator address and withdrawal history

The existing `addr.html` and `withdraw.html` tables now use authenticated
`GET /admin/get_addr_page` and `GET /admin/get_withdraw_page`, respectively.
They use the same page envelope, limits, defaults, literal search (including
displayed status/type labels), error behavior and stable primary-key sort
as the deposit page. Address sort fields: `id`, `createdAt`, `chainType`,
`autoCollect`. Withdrawal sort fields: `id`, `createdAt`, `chainType`,
`tokenSymbol`, `amount` (numeric), `withdrawType`. The exact status label
takes precedence over overlapping partial labels. Other displayed fields use
literal substring matching. Counts are not cross-request snapshots, and
global searches can still scan stored rows; only a bounded page is returned.

Address details display the same authorized public address metadata, wallet
reference and stored collection setting, not key material. The former GET
key-export action did not correspond to an authorized endpoint; the old
edit/delete controls also had no functional backend here. Those controls
are not offered by this read-only page. Withdrawal type is displayed using
its stored value rather than a misleading client-only editor. The existing
explicit authorization paths elsewhere, including their disabled defaults,
remain unchanged. These pages do not call those paths or change stored records.

The deprecated `/admin/get_addr_list` and `/admin/get_withdraw_list` complete
arrays are retained unchanged for existing clients, not silently capped.
The new read-only pages serialize ID and withdrawal amounts as exact
strings and omit undisplayed address memo/update metadata. The actual
H2/HTTP regression proves that the old arrays materialize all 480 rows
each; the new routes query a bounded 25-row page with database count.
The compiled-JAR MySQL smoke uses 480 records each, plus the opt-in
Chromium fixture described above.

### Local transaction-history pagination

`GET /wallet/v1/get_transaction` preserves the legacy page envelope and type
filter: `100` deposit, `200` withdrawal, `300` collection and `400` fee funding.
Each returned row now reports its actual requested category, including
collection and fee rows. Pages are zero-based, with `size` from 1 through 250;
invalid bounds or an offset outside JPA's signed integer range produce legacy
parameter error `501`, not a truncated success or a generic server error.
Database ordering is descending stored creation date, then descending primary
ID to distinguish equal timestamps. This avoids ties changing across pages of
an unchanged history. Offset paging is not a cross-request snapshot during
concurrent inserts/deletes. Reads neither acknowledge deposits nor alter chain
state, and the existing IP/token/reader authorization is unchanged.

### Historical dashboard aggregates

The existing authenticated `GET /admin/get_dashboard` returns the same row
counts and charts without loading all address, deposit and withdrawal entities.
A read-only repeatable-read snapshot fetches two scalar counts and grouped
deposit counts. The same grouped rows produce the deposit total and both
charts, rather than counting one snapshot and graphing another. Exact chain
strings (including case and blank entries) are distinct; null remains
the legacy `UNKNOWN` bucket. The date labels group by the stored calendar
month, sorted chronologically with the legacy `unknown` bucket last.
The chart totals still count historical records, including unconfirmed and
already delivered deposits; they are not amounts, balances, or settlement
counts. The database may still scan historical rows, but the application
receives only scalar/grouped results instead of the entire tables.

### Watch-only address import acknowledgment

The optional sync worker retires a pending watch-only import only when its
configured UTXO endpoint returns a matching legacy JSON-RPC reply with an
explicit null result and no RPC error. A missing chain or address, an
unsupported chain, a missed or malformed response, or a node rejection leaves
the row pending. The default path keeps [legacy `importaddress`](https://bitcoincore.org/en/doc/26.0.0/rpc/wallet/importaddress/)
for existing nodes and forks. For newer Bitcoin Core only, set
`WALLET_BITCOIN_DESCRIPTOR_RPC_URL` to the operator-controlled, wallet-scoped
`http(s)://host:port/wallet/<wallet-name>` endpoint of a dedicated descriptor
wallet created with private keys disabled. The service verifies the wallet,
then uses [`getdescriptorinfo`](https://bitcoincore.org/en/doc/32.0.0/rpc/util/getdescriptorinfo/)
and [`importdescriptors`](https://bitcoincore.org/en/doc/32.0.0/rpc/wallet/importdescriptors/)
for a single public `addr()` descriptor with `timestamp:"now"`. It retries
an unacknowledged row and never falls back to a different endpoint. This
does not request a historical backfill, import keys, or change balance,
payment, or deposit-finality behavior. Keep node RPC credentials secret,
verify node network and endpoint, and review Bitcoin Core's backup and
recent-rescan guidance before enabling it. No configuration is needed
for existing legacy and non-Bitcoin endpoints.

### Ethereum transaction details: observed execution fee

Ethereum `get_transaction?type=100` reports the observed execution fee in
native units from a matching mined receipt: gas used times effective gas price.
For fixed-price transactions with a matching receipt, the declared unit price
is used only if the receipt has no effective gas price. Pending transactions,
inconsistent or missing receipts, and unsupported or blob transactions have
an unknown fee (`null`), not zero and not the transaction's gas limit times
its advertised price. This is an execution-gas observation, not a finality
check, an L2 data-fee calculation, or a withdrawal/sweep estimate.

The native detail routes use the same receipt to set `pass=true` and
report the exact top-level transaction value only when the matching receipt
explicitly succeeded. A revert, pending transaction, or missing/ambiguous
evidence returns `pass=false` and no executed value. A reverted transaction
can still report a verified fee. This is the top-level native value, not
net delivery after internal calls or protocol finality.

For direct ERC-20 `transfer` details, a token amount and `pass=true` require
positive matching standard Transfer events in an explicitly successful receipt,
with decimal precision read at its block. The signed input identifies the
intended recipient, not the delivered amount. Reverted/pending/inconsistent
transactions, other contract methods and missing evidence return no token amount
(`null`, `pass=false`), even if a reverted transaction paid a verifiable gas fee.
This does not verify finality or cover router/internal transfers.

### Ethereum scan checkpoint

The Ethereum scanner still replays its configured recent block window to
refresh observations. The saved forward checkpoint no longer moves backward
during that replay. An unavailable or lagging node leaves it untouched, and a
failed replay retries without lowering it. Confirmation counting is unchanged.
This is a single scanner behavior, not a multi-worker lock or reorg repair.

### Ethereum execution status and native deposit retry

The legacy boolean `/wallet/v1/check_tx_status` returns true only when the
configured Ethereum node reports a mined receipt for the requested hash with
explicit [success status](https://eips.ethereum.org/EIPS/eip-658). False means
no success has been verified, including pending or unsupported chains; it
does not uniquely mean reverted. An RPC error remains an operational error.

The native Ethereum deposit scan requires a positive exact wei quantity and a
successful receipt matching the scanned transaction and block before crediting.
A valid zero-wei operation creates neither a native deposit nor a collection
job. A matching explicit revert is skipped. An unknown native amount, or an
absent, ambiguous or conflicting receipt for a possible credit, holds the
checkpoint for retry. This does not change token processing or establish finality.

### Direct ERC-20 deposit receipt evidence

For an already supported direct ERC-20 transfer to a tracked address, the
scanner checks the successful mined receipt against the scanned transaction
and block. It credits positive units from matching [ERC-20 Transfer events](https://eips.ethereum.org/EIPS/eip-20)
for the configured contract, sender and recipient, not the calldata amount.
Token decimals must be a complete ABI response at that block height. Matching
reverts and observed transactions with no matching positive event do not
credit. Missing, ambiguous or inconsistent evidence prevents checkpoint
advance. Sequential retry refreshes the matching chain, transaction, asset
and recipient; a conflicting historical amount is not rewritten. This
does not add routed or internal swaps/transfers, and does not establish
finality, multi-worker uniqueness, or historical reconciliation.

### Fee calculation units

The existing v1 Ethereum `calculation_fee` route accepts a non-negative
integer gas price in gwei and a positive gas limit; it returns the exact
product in wei without machine-integer overflow. An explicit zero gas price
is preserved, and missing or negative parameters return a parameter error.
This is arithmetic for the supplied parameters, not a node quote, an
execution fee, or authorization. The existing Bitcoin result remains in BTC.

### ERC-20 balance queries

The Ethereum token `get_address_balance` route displays a value only after
the configured node supplies complete ABI words for both `balanceOf` and
`decimals`. A genuine zero balance and valid zero-decimal tokens still work;
empty, short, malformed or out-of-range metadata returns balance-unavailable
rather than an assumed zero or incorrectly scaled amount. This only changes
the read-only API; it does not change the existing network/block selection,
withdrawal or sweep paths.

### TRON scanner block envelopes

The TRON poller accepts only a block envelope at the requested numeric
height before it processes transactions or persists the checkpoint. A
successful HTTP status alone does not indicate a successful node reply.
A valid empty Java-Tron block may omit the transaction list: the scanner
accepts that representation only with the documented empty transaction root.
Wrong-height, error, malformed or incomplete replies keep the current height
retryable. These are structural checks on the configured FullNode response,
not independent transaction-root recomputation or finality verification.

### TRON native deposit amount units

For a native transfer to a tracked address, the scanner accepts only a
positive integral SUN amount in Java-Tron's signed 64-bit transfer range.
It stores the exact base-unit conversion, not a narrowed, truncated or
defaulted number. Invalid amount or unreadable recipient evidence keeps
the block retryable; an unrelated recipient does not require its amount to
be parsed. This is not a change to TRC-20 receipt handling or settlement.

### Direct TRC-20 deposit receipt evidence

For an already supported direct TRC-20 transfer to this wallet, the
configured FullNode's matching transaction and block-height receipt must
explicitly report successful execution. The scanner uses the amount from a
single matching standard Transfer event for the configured contract, sender
and recipient, not calldata. A complete matching receipt with explicit
false return and no logs, or a confirmed list with no matching event, does
not create credit. Missing or ambiguous evidence leaves the block retryable.
Exact sequential replay only refreshes the same recorded amount; conflicts
need reconciliation and are not rewritten. This does not add support for
routers or multi-event deposits, independently verify finality, or claim
historical metadata or multi-worker uniqueness.

### Omni checkpoint and replay

Omni's configured history window still rechecks recent blocks. A scanner
run saves only newly processed heights strictly above its current high-water
mark; a failing historical replay cannot lower the saved progress. A node
behind that checkpoint leaves it untouched until the node catches up, and
a young chain does not query negative heights. This is not automatic reorg
reconciliation or a multi-worker database locking guarantee.

### Omni transaction and block correlation

Omni scans only use a detail reply when its transaction ID and containing
block match the listed result and the configured node's block hash at the
scanned height. An explicit invalid result is skipped; missing validity,
unexpected identity, or lack of confirmed evidence keeps the height
retryable. Positive amounts keep their exact decimal representation.
Confirmation counts do not exceed the tip sampled for that scan. This
does not independently prove the node's canonical chain or finality.

### Ethereum scan block identity

With active tracked addresses, Ethereum block scanning checks the requested
numeric height and returned block hash, and checks the entire full
transaction list for matching block identity before writing any deposit. A
hash-only list, missing list, duplicate or conflicting transaction cannot
silently advance scanning. A valid explicit empty list remains acceptable.
This validates configured provider data shape and identity, not an independent
transaction-root calculation, canonical-chain attestation or finality.

### Native Bitcoin-family scan checkpoint

The Bitcoin, Bitcoin Cash, Bitcoin SV, Litecoin, Dash and Dogecoin native
scan paths share one checkpoint rule. They still recheck the configured
recent-block window, but only newly processed heights above the saved
checkpoint are persisted. A lagging node or failing historical replay
cannot lower that checkpoint, and a young chain never requests a negative
height or reprocesses genesis. This does not perform reorg reconciliation,
change transaction confirmation rules, synchronize concurrent scanners, or
enable native UTXO scanning in the default scheduler.


### Wallet route inventory and token catalog

Authenticated clients can call `GET /block_chain/v1/get_chain_capabilities`
to distinguish configured token symbols from the backend routes actually
declared for each chain. It returns `liveVerification: "NOT_PERFORMED"`
and a sorted chain inventory, even when the token catalog is empty. The
`catalogSymbols` list preserves the chain/symbol relationship and exact
spelling; it is not a token address, token identity or denomination
registry. Unknown catalog chain identifiers are returned without
imagining any backend routes for them.

Route booleans mean **declared paths only**; they cannot authorize a
withdrawal or establish node availability, signer setup, balance correctness,
settlement or production approval. `schedulerStartupSwitchOn` reports the
scheduler's case-insensitive literal `true` startup gate; aliases such as
`on` do not create the scheduler. `withdrawalGlobalSwitchOn` reports only
the global withdrawal switch. Neither field reports per-chain
configuration or a durable execution result. Native
Bitcoin-family scanning is `IMPLEMENTED_NOT_SCHEDULED`; the current
Omni stage refers to tokens, not native Bitcoin scanning. ETH and TRON
scanner entries explicitly describe stages, not active jobs or confirmed
deposits. New SDK identifiers such as SOLANA, SUI and NEAR are distinct
from enabled wallet routes. This isolated [joint nonproduction observation
research](JOINT_NATIVE_OBSERVATION_RESEARCH.md) combines independent,
default-disabled [Solana native lamports](SOLANA_NATIVE_OBSERVATION_RESEARCH.md)
and [Osmosis testnet native bank balance](OSMOSIS_NATIVE_OBSERVATION_RESEARCH.md)
read-only routes, not generic chain balance support or a wallet operation. No RPC endpoint, credential, wallet address,
or actual transfer is accessed by this inventory. It is not a network
health endpoint.

For BITCOINCASH, `bchNativePaymentAdapter` explicitly reports
`LEGACY_NODE_SIGNING_DISABLED_TYPED_ADAPTER_NOT_INTEGRATED`; the old
withdrawal and collection route is hard blocked rather than treated as
a typed Core 3.0 component. Both BCH and BSV have
`legacyForkOutboundSafety=LEGACY_NODE_SIGNING_BLOCKED` and
`nativeWithdrawalRoute=false`, independent of enabled policy switches.
Other capability and public scan/address import behavior remains.
See the [BCH migration checklist](BCH_3_0_MIGRATION.md).

Existing `GET /block_chain/v1/get_support_token` retains its independent
`chain` and `symbol` lists. Both dimensions now come from one read of the
catalog; clients needing exact pairs or route availability should use
the new inventory instead.
