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

This covers native and ERC-20 user-initiated EVM withdrawals for the existing
legacy gas-price model. It does not introduce EIP-1559 quoting, persistent
nonce or output reservations, durable request idempotency, uncertain-broadcast
reconciliation, reorg handling, or financial delivery/finality guarantees.
Scheduled sweeps, fee funding, and other chain families still require separate
financial-path review.

## Offline durable-ledger candidate

A new persistence primitive and explicit SQL migration can be exercised
independently in local file-backed database tests. The application does **not**
instantiate this ledger in any production route or require its tables on
startup. No scheduler or endpoint calls it. The primitive covers one
case-sensitive idempotency scope, exact EVM nonce or UTXO outpoint claims,
all-or-none claiming, single signing/submission ownership, and conservative
unconfirmed/unknown/reorg transitions. The same reservation namespace spans
withdrawals, sweeps, and fee funding for a configured network, rather than
separating each caller into its own unsafe nonce pool.

A later integration must construct the validated intent fingerprint, verify
configured network identity and signed transaction semantics, consolidate all
routes for each account/output and guard signer transport. The candidate
workflow re-runs these persistence tests under real MySQL against a dedicated
throwaway fixture schema bound to runner loopback. An observation or reorg
marker is caller-supplied chain evidence here, not chain validation. An
unconfirmed or reorganized intent keeps its reservation; it is never treated
as a new payout.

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
- An explicitly configured positive daily cap blocks withdrawals until
  per-asset, atomic durable daily accounting is implemented. Counting past
  transactions or comparing a request to the daily number alone is not a
  daily spending limit.

The guard is a v1 user-withdrawal entry check, not a substitute for durable
reservations, coordinated policy updates, separate signer credentials,
or review of independent sweeps and fee-funding jobs.

## Offline accounting extension

The daily-budget SQL migration layers on top of the disconnected outbound
ledger. In this candidate, apply both migrations only in isolated fixture
databases. A UTC-day bucket is scoped by canonical network and asset. Exact
unsigned amounts are reserved in the same transaction as a spend resource,
without exceeding a configured maximum. Replays retain the first day's
charge. Only a pre-sign cancellation refunds the original day; signing,
network timeout and a reorganization never do. Existing v1 requests still
reject configured positive daily caps until a production adapter provides
authority, canonical asset identity, a trusted UTC clock and complete routing.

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

In a single wallet process, sends for the same network/account are serialized.
A missing, rejected, mismatched or timed-out write response is conservatively
treated as uncertain and further attempts from that account are refused for
the life of that process; a pending nonce change is not evidence that the
original payment did or did not happen. Before restarting or retrying,
an operator must independently reconcile the transaction. This stop is not
durable and is not shared between processes. The previously tested durable
ledger remains disconnected, and a matching RPC hash is not mined inclusion,
confirmed delivery, or a settlement guarantee. Existing production flags
remain off by default.
