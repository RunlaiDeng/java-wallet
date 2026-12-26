# Osmosis native balance observation (isolated testnet research)

This document records the original RC27 research baseline and its historical
network/test evidence. The [historical RC30 development source](RC30_CONSUMER_RESEARCH.md)
preserves these defaults and routes without treating historic public-network
checks as fresh RC30 evidence.

The original separate RC27 consumer research candidate implemented **one** read-only
backend operation for Osmosis testnet `osmo-test-5`. It does not enable
generic Cosmos, Cosmos Hub, Osmosis mainnet, CW20/CosmWasm or IBC balances,
wallet address creation, private keys, transaction history, fee estimation,
staking operations, deposit scanning, custody, withdrawals, signing or
broadcasting. It is not production acceptance or a stable release.

## Public network and protocol evidence

Official references:

- [Osmosis public endpoints](https://docs.osmosis.zone/integrate/endpoints/)
  and [current testnet configuration](https://docs.osmosis.zone/build/cosmwasm/beaker/config/):
  the current testing LCD/RPC hosts are on `testnet.osmosis.zone` and the
  chain is `osmo-test-5`, separate from `osmosis-1` production.
- [Cosmos SDK v0.50.14 bank query schema](https://github.com/cosmos/cosmos-sdk/blob/v0.50.14/proto/cosmos/bank/v1beta1/query.proto)
  defines the single-coin balance query by denomination, distinct from
  spendable balance. The SDK amount is a decimal string.
- [Cosmos SDK v0.50.14 Int bounds](https://github.com/cosmos/cosmos-sdk/blob/v0.50.14/math/int.go)
  and [Osmosis testnet asset definition](https://github.com/cosmos/chain-registry/blob/master/testnets/osmosistestnet/assetlist.json):
  non-negative balance values fit a 256-bit magnitude; the fixed native
  base denomination is `uosmo` and the OSMO display exponent is 6.

A public read-only check on December 24, 2026 UTC, using the ordinary
environment HTTPS connection with no account or credentials, observed:

| Official testnet request | Result |
| --- | --- |
| LCD `/cosmos/base/tendermint/v1beta1/node_info` | HTTP 200, network `osmo-test-5`, app version 33.0.0 |
| RPC `/status` | HTTP 200, network `osmo-test-5`, separately reported height 84909743, catching_up false |
| LCD `/cosmos/staking/v1beta1/params` | HTTP 200, `bond_denom: uosmo` |
| LCD native bank balance of the synthetic address below | HTTP 200, `{"balance":{"denom":"uosmo","amount":"0"}}` |
| LCD `/cosmos/bank/v1beta1/denoms_metadata/uosmo` | HTTP 404, no runtime denomination metadata established |

The balance response exposed **no** `x-cosmos-block-height` header; the
separate RPC status height is **not** a balance's observed height.
No account was created or funded: the public synthetic address
`osmo176g6e3nhvauxe77xawxw7s0kedfrfnl7h6xruh` encodes the first 20 bytes
`f691acc67767786cfbc6eb8cef41f6cb5234cffe` of SHA-256 of the public UTF-8
fixture label `java-wallet osmo-test-5 native balance public fixture 2026-12-24`.
It is not derived from a wallet key. No test tokens were requested or moved.

## Authenticated API

`GET /block_chain/v1/get_osmosis_native_balance?address=<public-osmo-account>`

The existing operator token/IP gate applies and the restricted deposit
reader is denied. Exactly one account address is accepted; the pinned RC27
SDK verifies lowercase canonical Bech32 with HRP `osmo`, checksum and a
20-byte account payload. Other HRPs, uppercase strings, incorrect
checksum, 32-byte CosmWasm contract addresses and every extra parameter
are rejected. Nothing accepts user-selected denominations, endpoints,
credentials, chain IDs, block heights or any signing inputs.

The configured same trusted LCD is queried only with three fixed GETs:
check `node_info.default_node_info.network == osmo-test-5`, check
`staking params.bond_denom == uosmo`, then request the bank
`/cosmos/bank/v1beta1/balances/{address}/by_denom?denom=uosmo`.
Missing or incompatible identity/denomination halts before the balance
query. This checks a trusted node's own reported identity, not a
cryptographic light-client proof or protection from a malicious
provider. The returned amount must be a canonical nonnegative integer
decimal string and fit the SDK's 256-bit limit, with exact conversion of
the fixed testnet asset using the documented 6 decimal places. No wallet
table, key material, on-chain transactions or balance mutation is used.

The **actual authenticated wallet HTTP route** later passed the opt-in
public fixture on December 24, 2026 at approximately 00:17 UTC.
It returned precisely the data shown below, with the source-height
unavailable. This used the normal environment HTTPS proxy and trusted
system Java CA store. The first attempt with an older JDK's own
trust store failed closed with API code 515 and a separate standard
Java HTTPS identity probe identified certificate-path validation
failure. Selecting the pre-existing trusted system Java CA store
then allowed standard HTTPS identity and the actual wallet endpoint
to succeed; certificate/hostname checking stayed on. Neither attempt
created or funded an account. The successful fixture also independently
checked that wallet address, deposit and withdrawal tables remained empty.

The successful observed response was:

```json
{
  "code": 200,
  "msg": "success",
  "data": {
    "chainId": "osmo-test-5",
    "address": "osmo176g6e3nhvauxe77xawxw7s0kedfrfnl7h6xruh",
    "denom": "uosmo",
    "amountBaseUnits": "0",
    "displayAmount": "0.000000",
    "symbol": "OSMO",
    "displayExponent": 6,
    "blockHeight": null,
    "heightStatus": "UNAVAILABLE",
    "source": "OFFICIAL_TESTNET_LCD"
  }
}
```

For a valid single positive `x-cosmos-block-height` or Cosmos
[gRPC-Gateway response metadata](https://github.com/cosmos/cosmos-sdk/issues/24049)
header `grpc-metadata-x-cosmos-block-height` actually returned by the bank
query, the response instead uses the exact string height and `NODE_REPORTED`.
The two spellings, if both present, must each appear once and agree. Missing
height stays null; repeated, conflicting, malformed, zero, negative and
out-of-range height fail rather than guessing.
A legitimate zero differs from unavailable/malformed data. The endpoint
observes a node-reported native **bank** balance (not necessarily
spendable funds, vesting/staking position, token inventory, ownership,
independent finality or a cross-request snapshot). Local fixtures are
separately identified as `LOCAL_TEST_FIXTURE`.

Invalid input is `501`; disabled or invalid configuration is `509`;
malformed/unavailable upstream observation is `515`, using the existing
empty-data error envelope, no numeric value, and no exposed upstream
URL or raw body. No redirects, third-party fallback or arbitrary methods
are used. Each response is limited to 64 KiB with an overall call timeout
of three seconds per local fixture call and twelve seconds per public
testnet call. The wallet response is `no-store`. The public HTTPS client
uses the process's normal trusted JVM proxy/TLS configuration; it never
sends client credentials. Literal local fixtures are accessed without
a proxy.

## Fresh public testnet response-header evidence

On December 26, 2026 UTC, the same official LCD identified `osmo-test-5`
and `uosmo`, and listed its public `distribution` module account
`osmo1jv65s3grqf6v6jl3dp4t6c9t9rk99cd80yhvld`. The existing Wallet
HTTP route, with exact RC31 and disposable H2, observed its positive
bank balance but previously reported `UNAVAILABLE` for the height. The
LCD supplied the height in gRPC-Gateway response metadata instead of the
plain header. The updated route returned `62199658350513` uosmo
(`62199658.350513` testnet OSMO) and height `85187336` as `NODE_REPORTED`.
A separately issued direct GET to the same official bank endpoint pinned
to that height returned the same exact amount and metadata height.

Neither the module account nor Wallet's address, deposit or withdrawal
tables were modified. No keys, faucet request or transactions were used.
This compares the real Wallet entry point with the official LCD wire
response, not independent providers, consensus finality or spendability.

## Configuration and acceptance boundary

The feature is off by default. Inside an isolated nonproduction
instance only:

| Setting | Value |
| --- | --- |
| `WALLET_OSMOSIS_OBSERVATION_ENABLED` | `true` |
| `WALLET_OSMOSIS_OBSERVATION_CHAIN_ID` | explicitly `osmo-test-5` |
| `WALLET_OSMOSIS_OBSERVATION_LCD_URL` | explicitly `https://lcd.testnet.osmosis.zone/`, or literal `http://127.0.0.1:<port>/` for a trusted disposable fixture that reports the testnet identity |

No default URL, mainnet, arbitrary public host, credentials, alternate
path, query, fragment, userinfo or proxying local endpoint to production
is allowed. The generic `get_address_balance?chain=COSMOS` retains its
unsupported behavior. Capability inventory's dedicated
`osmosisNativeBalanceObservation` on the `COSMOS` entry declares
`TESTNET_DISABLED`, `TESTNET_MISCONFIGURED`,
`TESTNET_CONFIGURED_LOCAL_FIXTURE` or `TESTNET_CONFIGURED_PUBLIC_LCD`,
and `NOT_APPLICABLE` for all other chains. These are configuration
and route declarations, not a live health or production capability
certificate. `liveVerification: NOT_PERFORMED` remains unchanged.

The normal test suite uses the actual wallet HTTP endpoint with H2 and a
closed synthetic local LCD. It checks SDK address validation, exact
256-bit and small values, zero, native denomination and network identity,
unavailable/invalid height, malformed response, time/size limits, no
redirect or credential forwarding, permissions, unchanged wallet rows,
and configuration/default denial. The official compiled-JAR/MySQL
smoke explicitly checks that the new endpoint is still disabled by
default. The separate opt-in public test `./gradlew verifyOsmosisPublicObservation`
uses the actual authenticated wallet HTTP route, the exact public test LCD,
the fixed synthetic address above, and a disposable H2 state. It is not
part of ordinary tests or CI; if the host uses a trusted JVM HTTPS proxy,
normal JVM `https.proxyHost`/`https.proxyPort` and the already trusted
system `javax.net.ssl.trustStore` may be supplied. Do not disable TLS
verification or add an unverified trust anchor. No transfer, signing, funded account, private
key, live mainnet or release is in scope.
