# EVM withdrawal arithmetic and pre-sign checks

The legacy user withdrawal endpoint takes a decimal transfer amount, an
integer gas price in **gwei**, and a gas limit. The application compares native
balances in wei and token balances in integer token base units.

- A native withdrawal requires enough wei for the principal **plus** the
  product of gas limit and gas price. Multiplication uses arbitrary-precision
  integers before conversion from gwei to wei.
- An ERC-20 withdrawal checks its token balance and its native fee balance
  separately. The exact checked token units are the same units subsequently
  encoded into the transfer. Amounts below the token's smallest unit or
  requiring truncation are rejected; no string/number round trip is used.
- Missing or malformed token decimals/balance ABI responses fail closed.
  A valid zero-decimal token is allowed, while an empty response is not
  interpreted as zero decimals.
- These checks run before requests to the signer or writer. In the original
  nondurable mode they run before the nonce read. In explicitly enabled durable
  mode, the immutable intent's lane and nonce are first persisted; a new pending
  balance check then runs under that lane before signing may be claimed.
  Tests call real withdrawal and scheduler entry points with read-only local
  doubles. They install neither a live RPC node nor a real signer.

This covers existing legacy gas-price EVM withdrawals. It does not add
EIP-1559 or any settlement guarantee. Non-EVM routes are outside this change.

## Existing v1 withdrawal safeguards

The global withdrawal switch is off by default. Where it has already been
explicitly enabled, requests without a chain or withdrawal policy row retain
v1 compatibility. An existing row is never silently ignored: a disabled or
incomplete chain/withdrawal setting blocks the request before address lookup,
nonce access, signing, or RPC.

- Operations writes to the withdrawal policy, and chain changes affecting
  withdrawal permission, require an authenticated operator whose database ID
  is explicitly present in `WALLET_WITHDRAW_POLICY_ADMIN_USER_IDS`
  (comma-separated; default empty). Authentication, IP policy and the
  dedicated deposit-reader restriction still apply. The `X-Admin-User`
  request header does not grant authority or set the audit identity.
- A present policy requires `withdrawEnabled=true` and
  `manualReviewEnabled=false`. Required manual review blocks v1 withdrawal;
  there is no automatic review queue or approval endpoint.
- A positive maximum automatic amount is in the chain's **native major
  units**, checked exactly per request. It cannot authorize an ERC-20,
  TRC-20, or Omni token withdrawal, nor raw contract call data on the native
  route. Zero in an explicitly valid policy means
  that this particular cap is not configured; blank, malformed or missing
  amounts block requests rather than reinterpreting the cap as zero.
- A configured positive daily cap blocks withdrawals unless the optional
  durable mode is active and the request is a plain native EVM withdrawal.
  The exact native cap is reserved in the same transaction as the nonce;
  token and contract calls are still refused under that policy.

The guard is a v1 user-withdrawal entry check, not a substitute for durable
reservations, coordinated policy updates, separate signer credentials,
or review of independent sweeps and fee-funding jobs.

## Legacy EVM network and signing boundary

The native/token withdrawal, native/token collection and fee-funding routes
share one gateway. It validates the configured chain identifier with
[`eth_chainId` (EIP-695)](https://eips.ethereum.org/EIPS/eip-695) on the
same RPC client used for the balance, pending nonce, and write paths.
It rechecks identity before signing and before a write. Node identity here
means the reported chain ID of the configured RPC endpoint; it is not an
independent consensus or canonical-chain attestation.

Nonces are exact integers and values outside the valid transaction range of
[EIP-2681](https://eips.ethereum.org/EIPS/eip-2681) are refused. External
signers retain numeric JSON for values inside the safe integer range; larger
nonces are decimal strings. The signer receives the validated decimal chain
ID. The wallet gateway conservatively keeps its original signed-Int-compatible
chain ID limit of 1,073,741,805, even though the newer bundled Tokencore
[EIP-155](https://eips.ethereum.org/EIPS/eip-155) encoder supports larger IDs.
This candidate does not expand the wallet gateway or external signer range.

Before a write, the wallet checks the output of either configured signer
against the expected network, source, recipient, nonce, amount, data, and
gas fields using the existing Web3j implementation. It calculates the hash
from the exact validated bytes and checks any reported hash. Only legacy
EIP-155 envelopes are accepted by these legacy gas-price routes; this does
not enable EIP-1559, a new network, or any production signer.

Without durable mode, sends for the same network/account are serialized
within a single process. A missing, rejected, mismatched or timed-out write
response stops subsequent attempts from that account for that process, but
this protection does not survive a restart or span processes. A matching RPC
hash is not mined inclusion, confirmed delivery, or a settlement guarantee.

## Optional durable EVM mode (disabled by default)

The opt-in startup flag is `WALLET_DURABLE_EVM_ENABLED`. Existing withdrawal,
scheduler and keystore switches remain off by default. To verify this mode
in an isolated environment, apply these additive InnoDB migrations in order:

1. `db/migrations/2026-12-22-outbound-ledger.sql`
2. `db/migrations/2026-12-22-outbound-daily-budget.sql`
3. `db/migrations/2026-12-22-evm-outbound-lane.sql`

The opted-in app refuses startup if a required table, InnoDB engine, primary
key, or the full operator/network/idempotency unique index is missing or
incompatible. Reapplying the create-if-absent migrations does not repair an
existing drifted schema. Neither this flag nor migration files authorize
production use. All instances in a rollout must share the
same authoritative database and mode, with all signing/scheduler processes
quiescent during migration; do not mix old and new instances or revert to
legacy sending with unresolved rows.

- v1 EVM withdrawals in durable mode require explicit `from` and `gas`
  values and one `Idempotency-Key` of 1–80 ASCII letters, digits, dots,
  dashes or underscores. The key is scoped to the authenticated account ID and
  verified EVM network. Caller-supplied identity is not used. The normalized
  spending terms must match; configuration, amount or data changes yield a
  conflict instead of rewriting an intent. Arbitrary caller-supplied call
  data is not accepted in this mode. The header is allowed only on exact
  configured browser origins. This does not add wallet-ownership roles
  beyond the existing authenticated operator model.
- Native and ERC-20 collections and fee funding use their persisted queue row
  IDs with distinct, internal operation tags. A grouped fee with multiple
  live rows is refused because a stable fee-group identity is not yet defined.
  All five routes use the same network/account lane and nonce namespace.
- Native withdrawal caps use exact wei and a UTC-day bucket keyed by network
  and asset. This cap counts native withdrawal principal, not network gas,
  internal sweeps, fee funding, tokens, or swaps. The shared MySQL database
  supplies the UTC day in the budget transaction. Policy edits must be
  coordinated with in-flight requests; there is no automatic approval workflow.
- The database claims the intent, network/account lane, nonce and applicable
  cap before invoking the signer. Under that lane, all five service entries
  reread the pending sender balance for the exact already-planned terms:
  native withdrawal, native collection and fee funding require principal
  plus maximum gas fee; token withdrawal and collection require token
  principal and native maximum fee separately. Scheduler reads that choose
  amounts before the lane are not sufficient pre-sign evidence. The existing
  daily cap continues to count native withdrawal principal only.
- A failed new precheck may cancel only the original intent before signing
  has begun. The transition atomically releases its nonce, exact active
  lane and its original daily hold, leaving the prior nonce floor unchanged.
  An already advanced same-key intent cannot be canceled and may only
  acknowledge its already stored receipt. A canceled key is terminal;
  no automatic retry, replacement or fresh queue identity is created.
  If the process dies before the precheck completes or cleanup cannot be
  committed, the reservation remains; only the same immutable pre-sign
  intent can be checked again under the existing reservation, or otherwise
  needs manual review. No timeout-based reset is introduced.
- Signing and submission transitions remain separate. A signed transaction
  is not automatically replayed. No raw signed transaction bytes or raw
  signer credentials are persisted.
- The same key and unchanged normalized request can return an already accepted
  hash without re-signing, resending, or inserting another legacy history row.
  Earlier routing/fee/policy checks and the scheduler's planned amount
  computation can still reject a repeat. Authenticated `GET /wallet/v1/send_status` with the same
  `Idempotency-Key` reads that operator's stored state without querying a node. If an acceptance survives but a legacy history write
  fails, reconcile the history with the durable record instead of retransmitting.
- Unknown, failed-to-record, or interrupted signing/submission keeps the
  active account lane, even when the node's pending nonce advances. A known
  matching response releases the lane and retains a floor and nonce record;
  it is not finality or a durable monetary hold. No automatic confirmation
  transition, account unlock after signing, resend or timeout-based refund
  exists. Operators must review interrupted and reorganized transactions.
  A pending balance response from a configured node can still be stale after
  an acknowledgement; holding the lane through a new read does not make the
  response canonical or prevent cumulative excess if the node is lagging or
  external writes occur. No durable principal-plus-maximum-fee reservation,
  token/native hold settlement or trusted balance-anchor scheme is added.
  Unknown historical exposure and reorgs need review; do not mix modes or
  deploy this as proof of aggregate solvency.

The CI acceptance uses temporary H2 and MySQL, synthetic node and signer
substitutes, and separate JVM workers against the same disposable MySQL store.
It does not verify a real chain, own funds, or a production deployment.

For a durable withdrawal, repeating the same authorized and unchanged intent
returns its already-recorded transaction ID even if its earlier submission
reduced the available balance. A new withdrawal still needs the current
native amount plus fee, or the current token and native fee balances, before
signing, after the durable nonce and lane claim. This closes the ordinary
pre-reservation stale-read interleaving between cooperating requests, not
stale-node or outside-process spending. An ERC-20 replay may still read the
token denomination to match exact calldata. This repeat acknowledgement is
not finality; use the scoped status/receipt rules below.

## Optional EVM receipt observation (disabled by default)

1. Keep the three durable migrations above, then apply
   `db/migrations/2026-12-22-evm-receipt-observation.sql`.
2. On the isolated wallet, set `WALLET_DURABLE_EVM_ENABLED=true` and
   `WALLET_EVM_RECEIPT_OBSERVATION_ENABLED=true`. Choose an inclusion depth
   with `WALLET_EVM_RECEIPT_CONFIRMATION_TARGET` (default 12, range 1–10000).
3. An authenticated operator can POST `/wallet/v1/observe_send_receipt`
   with the same `Idempotency-Key` used for their original withdrawal. The
   request has no transaction hash or URL input. It uses only the configured
   EVM node and a stored validated transaction with a reserved nonce and a
   recorded or attempted submission. Disabled, wrong-scope or unsubmitted
   requests never contact a node. The original `send_status` GET remains a
   separate database-only read.

Only `eth_chainId`, `eth_getTransactionByHash`,
`eth_getTransactionReceipt`, `eth_blockNumber` and
`eth_getBlockByNumber` are sent. Transaction and receipt coordinates must
agree with the authorized chain, stored transaction and nonce, and the hash
must appear at the same transaction index in the block returned by number.
The node is a trusted operational dependency; this is not a light-client
proof or an independent consensus quorum.

`NOT_SEEN` and `PENDING` are observations, not negative payment proof.
`INCLUDED`/`DEPTH_REACHED` give block/confirmation decimally encoded
strings and separate execution status (`SUCCESS` or `REVERTED`). Depth uses
the lower of two reported heads, with matching inclusion reads around the
later sample. A head behind the receipt or recorded anchor is inconsistent,
not confirmation or reorg evidence. Reaching the configured depth is not
protocol finality. Successful execution does not
verify that a recipient received any amount or token. A malformed/missing
response does not become a confirmation or a reorg. A twice-confirmed
canonical change at the stored anchor height is reported as
`REORG_DETECTED` and retained across restarts for operator review. The
returned block in that state is the prior anchor, not a new inclusion.
There is deliberately no reset or automatic re-inclusion action.

Only the evidence table is written; an observation never changes payout
phase, nonce, daily limits, reservation or active account lane, and does
not call the signer or broadcast a transaction. Unknown outcomes remain
held. The compatibility boundary is the pinned legacy EIP-155 EVM sender,
not EIP-1559, arbitrary chain IDs, ERC-20 credit interpretation or non-EVM
withdrawals. Use only a reviewed, trusted node supporting these fields.

## TRON legacy spending amount boundary

Native TRX withdrawals use exact, positive integer sun (six decimal places).
Legacy TRC-20 withdrawals and sweeps use the contract's validated `uint8`
decimals and reject fractional base units, zero, and amounts above the
current Kotlin/Java adapter's signed-64-bit range rather than truncating.
That adapter does not yet expose the full on-chain `uint256` range.

A contract operation requires an explicitly positive energy fee cap in sun.
The wallet rejects caps above 15,000 TRX as an application ceiling; see the
[TRON FeeLimit guidance](https://developers.tron.network/docs/set-feelimit)
for independently configured network limits and separate Bandwidth fees.
Fee funding additionally rejects targets that cannot be stored in the
legacy signed INT queue column, before reading or funding an account.

Native sweeps and fee funding now distinguish an unavailable/mismatched
account response from a verified zero. TRC-20 balance and decimals
observations require a successful constant call and one canonical 32-byte
ABI word.

Legacy withdrawals, sweeps and fee funding now require a positive
[FullNode broadcast acknowledgement](https://developers.tron.network/reference/broadcasttransaction)
with the same top-level transaction ID as the attempted transaction before
recording it or updating queue state. A rejected or ambiguous reply surfaces
the original transaction ID for reconciliation; the transport does not retry
or sign a replacement. An acknowledgement is not confirmation or proof of a
recipient balance. These legacy routes still lack durable coordination of
retries across scheduler runs, workers or restarts. Reconcile uncertain
attempts before re-enabling legacy work. The signing interface and
transaction intent validation are unchanged; this is not a settlement gate.

## BCH/BSV legacy outbound routes blocked

The earlier native BCH/BSV withdrawal and collection implementations
exported signing material to a blockchain-node RPC. They have been
removed or replaced with an unconditional refusal before wallet lookup,
key export, RPC or transaction/queue mutation. This also applies when a
global withdrawal switch and stored per-chain policy allow an operation;
the existing scheduler did not execute the legacy collection methods.
The configured node client now permits only the public scan/fee/UTXO and
watch-only import operations used by these chains. Signing, key import,
broadcast and unknown/batch operations reject before parameter
serialization. The fixed refusal does not include request parameters,
credentials or provider exception contents. No actual key disclosure is
established by the source finding.

The prior fee/change planner remains covered as an offline arithmetic
component. It no longer authorizes or constructs a payable legacy node
transaction. The checksum-pinned core's separate typed BCH payment
primitive is not integrated here; there is no enabled BCH or BSV
withdrawal or collection replacement. Address creation, native scan
implementation (not scheduled), public watch-only import and stored
history remain. Do not infer settlement or release readiness from this
safety fix. See [BCH migration gates](BCH_3_0_MIGRATION.md).

## Optional durable TRON submissions (disabled by default)

Stop legacy TRON withdrawals, sweeps, and fee funding, reconcile in-flight
legacy attempts, then apply `db/migrations/2026-12-23-tron-submission.sql`.
Enable `WALLET_DURABLE_TRON_ENABLED` consistently across every worker using the
same wallet database, and configure `TRON_GENESIS_BLOCK_ID` to the independently
verified 64-hex genesis block ID of the intended node. Do not mix durable
and legacy processes. The migration must use InnoDB. The local node must
support the documented TRON FullNode HTTP prepare and broadcasthex endpoints.

A withdrawal requires the authenticated operator's `Idempotency-Key` and an
explicit sender. Collection jobs and fee funding scope the attempt to the
persisted queue row. The original request and submitting account are bound
to the same network for the life of the journal entry. A second worker does
not prepare or send a replacement while that account has an unresolved
attempt. Draft inspection and reference reads do not leave a sender hold if
they fail before a worker is elected to sign. After the claim commits,
`PREPARING` means signing may have started; never use a fresh key to bypass
it. The actual raw transaction ID is persisted before any network broadcast.
Transaction drafts must match the owner, destination, exact
amount, token contract and explicit fee cap, with a fresh reference block
verified through the configured node. Private keys and signed wire payloads
are not persisted in this journal.

`GET /wallet/v1/send_status_tron` reads the authenticated operator's original
attempt by the same idempotency key, with no node request. `PREPARING` may
have no transaction ID. `SUBMITTING` and `OUTCOME_UNKNOWN` hold the original
ID through timeouts, process loss, or failures committing local bookkeeping.
Do not create a replacement payment in those cases. There is no automatic
unlock, re-sign, resubmit, or operator reset endpoint. Review the original
ID using the node's read-only solidified transaction and receipt endpoints
before deciding how to recover it; the wallet does not perform that
reconciliation or simple retries automatically.

`BROADCAST_ACKNOWLEDGED` records only the FullNode's positive acknowledgment
of the same transaction ID, not inclusion, execution, payment or finality.
Fee funding leaves the queue unready until a later call independently
observes sufficient balance. Local bookkeeping is part of the acknowledgment
transaction. The only actual network dependency is the trusted configured
node, not an independent consensus quorum. This option does not change HSM
custody, enable bulk or token features, or attest to any production broadcast.
