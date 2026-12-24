# Solana native balance observation (nonproduction research candidate)

This document records the original RC27 research baseline and its historical
network/test evidence. The [historical RC30 development source](RC30_CONSUMER_RESEARCH.md)
preserves these defaults and routes without treating historic public-network
checks as fresh RC30 evidence.

The isolated RC27 consumer research branch added one read-only backend route.
It does **not** turn on Solana legacy address generation, wallet custody,
transaction history/detail, SPL or Token-2022 balance queries, fee quotes,
deposit scans, imports, withdrawals, signing, or broadcasts. It is not
a mainnet or live-testnet acceptance result, a release, a payment, or a
statement of support for all Solana operations.

## Protocol and API

Official references:

- [Solana getBalance](https://solana.com/developers/docs/rpc/http/getbalance):
  a public Base58 account address, requested commitment, unsigned 64-bit
  lamports and the context slot.
- [Solana getGenesisHash](https://solana.com/developers/docs/rpc/http/getgenesishash):
  cluster identity from a configured node.
- [Solana public cluster endpoints](https://solana.com/developers/docs/references/clusters):
  separate development/test and production networks. The known production
  full genesis hash is explicitly excluded from this research route (see the
  [Solana developer reference for full genesis identity](https://solana.com/developers/docs/payments/agentic-payments/x402)).

`GET /block_chain/v1/get_solana_native_balance?address=<public-address>`
uses the existing authenticated operator/IP gate. It accepts exactly one
canonical 32-byte Base58 public address, validated using the pinned
TokenCore SDK. It cannot accept a request-supplied RPC URL, cluster,
commitment, mint, token address, credential, signer or other parameter.
The configured trusted nonproduction endpoint must first report the
explicitly configured full genesis hash on each request. Then the
implementation asks that same fixed endpoint for `getBalance` with
`finalized` commitment. No data is written to the wallet database.

The successful legacy-style envelope has dedicated fields, for example
in a synthetic local fixture:

```json
{
  "code": 200,
  "msg": "success",
  "data": {
    "chain": "SOLANA",
    "cluster": "LOCALNET",
    "genesisHash": "<configured full genesis hash>",
    "address": "<canonical public address>",
    "commitmentRequested": "finalized",
    "slot": "9007199254740993",
    "lamports": "18446744073709551615",
    "sol": "18446744073.709551615",
    "source": "CONFIGURED_NONPRODUCTION_RPC"
  }
}
```

Both `slot` and `lamports` are exact unsigned u64 decimal strings; SOL is
the same raw account lamports divided exactly by 1,000,000,000, with
nine decimal places. A valid zero is distinct from unavailable data.
This is **node-reported native account balance**, not account ownership,
spendable balance, an SPL-token portfolio, a snapshot across accounts,
or independently verified finality. `commitmentRequested` explicitly says
what was asked of the node, not what has been independently proven. It
does not guarantee currentness; the node reports the context slot.

The default disabled or invalid configuration returns `509`. Invalid
public input returns `501` while an invalid/unavailable upstream observation
returns `515` without exposing its endpoint or raw error body. Missing,
null, negative, overflowing, fractional, string-encoded, duplicate or
otherwise malformed numeric fields, mismatched JSON-RPC IDs, error
envelopes and incorrect genesis identities cannot produce zero success.
Failure uses the existing empty-data error envelope, not a numeric result.
No redirect, fallback or arbitrary RPC method is used. Each of the two
requests has a three-second total deadline and a 64 KiB response limit.
The response is marked `no-store`. Existing authorization/IP/reader rules
are unchanged.

## Explicit nonproduction configuration only

The feature is off by default. For an isolated test instance only:

| Configuration | Permitted value |
| --- | --- |
| `WALLET_SOLANA_OBSERVATION_ENABLED` | `true` only in the isolated test instance |
| `WALLET_SOLANA_OBSERVATION_CLUSTER` | `LOCALNET`, `DEVNET` or `TESTNET` |
| `WALLET_SOLANA_OBSERVATION_RPC_URL` | `LOCALNET`: literal `http://127.0.0.1:<port>/`, a trusted local disposable validator/fixture only; `DEVNET`: `https://api.devnet.solana.com/`; `TESTNET`: `https://api.testnet.solana.com/` |
| `WALLET_SOLANA_OBSERVATION_GENESIS_HASH` | independently established canonical **full** 32-byte Base58 genesis hash of that nonproduction network |

No default RPC URL, pin, inferred cluster, mainnet URL, known mainnet
genesis, credentials, query, userinfo, alternate path or third-party RPC
is permitted. Do not point loopback at a production proxy. This is a
trusted-test-node observation, not a malicious-provider or Byzantine proof.
An operator must obtain and verify a public-cluster genesis pin and
complete independent nonproduction acceptance before using a public
endpoint. Do not suppress a mismatch by learning it from the same
untrusted response. Local fixture hashes are synthetic and must never be
used as live network pins.

`/block_chain/v1/get_chain_capabilities` still reports
`liveVerification: NOT_PERFORMED`; new
`solanaNativeBalanceObservation` declares only
`NONPRODUCTION_DISABLED`, `NONPRODUCTION_MISCONFIGURED`,
`NONPRODUCTION_CONFIGURED` (local configuration validates, not live success),
or `NOT_APPLICABLE`. It performs no RPC requests. The old generic
`chainBalanceRoute` remains false for Solana; the existing
`get_address_balance?chain=SOLANA` remains explicitly unsupported.

## Validation boundary

The actual HTTP/H2 integration test starts a local closed JSON-RPC mock
without credentials or real accounts. It validates SDK public format,
exact unsigned values and zero, pinned identity, fixed method and request
parameters, malformed upstream response rejection, permissions and no
wallet rows. Official CI continues running the compiled-JAR/MySQL default
configuration and checks that this route remains disabled. No public
Solana network has been exercised: the official devnet and testnet
hostnames failed DNS lookup in the isolated development environment on
December 23, 2026 UTC. This does not prove Solana itself was unavailable.
The historical isolated candidate used the exact RC27 artifact. The default
RC30 development source preserves the disabled research route; neither is
authorization to enable actual finance, public/mainnet payment or custody.
