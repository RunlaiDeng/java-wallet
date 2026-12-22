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
- These checks run before nonce allocation or requests to the signer or writer.
  Tests call the real withdrawal entry point with read-only local doubles. They
  install neither a live RPC client nor a signer.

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
ID. The pinned Tokencore RC12 legacy
[EIP-155](https://eips.ethereum.org/EIPS/eip-155) encoder uses signed Int
arithmetic for its recovery value, so the current gateway refuses configured
chain IDs above 1,073,741,805.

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

If any required table or its InnoDB engine is missing, the opted-in app
refuses startup rather than falling back. Neither this flag nor migration
files authorize production use. All instances in a rollout must share the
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
  cap before invoking the signer, and records signing and submission
  transitions separately. A signed transaction is not automatically replayed.
  No raw signed transaction bytes or raw signer credentials are persisted.
- The same key and unchanged normalized request can return an already accepted
  hash without re-signing, resending, or inserting another legacy history row.
  Earlier balance/fee/policy checks can still reject a repeat that no longer
  passes those checks. Authenticated `GET /wallet/v1/send_status` with the same
  `Idempotency-Key` reads that operator's stored state without querying a node. If an acceptance survives but a legacy history write
  fails, reconcile the history with the durable record instead of retransmitting.
- Unknown, failed-to-record, or interrupted signing/submission keeps the
  active account lane, even when the node's pending nonce advances. A known
  matching response releases the lane and retains a floor and nonce record.
  There is no automatic canonical-chain confirmation, account unlock,
  direct recovery endpoint, or timeout-based refund in this stage. Operators
  must independently reconcile interrupted or reorganized transactions;
  consumers must not interpret a submitted hash as finality.

The CI acceptance uses temporary H2 and MySQL, synthetic node and signer
substitutes, and separate JVM workers against the same disposable MySQL store.
It does not verify a real chain, own funds, or a production deployment.
