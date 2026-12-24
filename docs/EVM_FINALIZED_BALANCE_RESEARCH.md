# EVM finalized balance evidence research

This isolated Java Wallet candidate adds an internal read-only primitive, not
an API route, spend gate, credential change, deployment, or account reconfiguration.
It does not connect to the outbound ledger, authorize funds, settle withdrawals,
or release any reservations from the separate durable-reservation experiment.

Inputs are two independently operated Ethereum execution RPC endpoints, a
verified expected chain ID and genesis hash, a trusted minimum checkpoint
height, freshness policy, an account, and optionally one supported ERC-20
contract. The two sources must agree on the canonical hash of a common
finalized block and on the exact native wei and optional token base units.
Using different URLs alone does not establish operational independence.
Do not use providers that treat finalized as an alias for latest.

The method fetches state by the same block hash on both sources using
[EIP-1898](https://eips.ethereum.org/EIPS/eip-1898) with `requireCanonical: true`.
It rechecks canonical identity and finalized monotonicity after reading.
Unavailable, unsupported, inconsistent, stale or future-dated observations
never return a balance. Empty, noncanonical, and partial values are not zero.
It calls only eth_chainId, eth_getBlockByNumber, eth_getBalance and
the fixed ERC-20 balanceOf eth_call (if requested). It never reads secrets,
signs, sends, or stores anything. The existing receipt observer is unchanged.

Agreement is not independent protocol finality or a verified state proof.
The source operators and provenance of the minimum checkpoint remain trusted,
and provider clocks, fork behavior, actual receipt reconciliation, legacy
writers, real HSM, rolling deployment, and spend-state integration still
require independent deployment-specific validation. Tests use synthetic
loopback JSON-RPC only; even a public zero-balance read would not be payment
evidence.
