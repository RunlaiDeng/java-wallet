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
