# Transaction and receive-address review

These are operator tools. They never load a keystore, invoke a signer, save a
wallet record, broadcast, or authorize spending. Legacy withdrawal and sweep
flows are unchanged. A report does not guarantee that the next transaction
will match it.

## Try the screens

Sign in with an existing operator account and use the sidebar links
**交易核对** and **收款地址核对**. Start with the built-in public examples.
Never fund a test address. Static review sends its fields to this Wallet
server, with no blockchain RPC. Keep the backend and its logs private.
Do not paste secrets or live private permit signatures. For entirely local
review, call the underlying SDK in your application.

| Operator route under `/block_chain/v1/` | Input | Behavior |
| --- | --- | --- |
| POST `review_receive_address` | `family`, `network`, `address` | Canonical address, routing details, warnings and optional address-only QR modules |
| POST `review_evm_transaction` | Proposed EVM call and fee fields | Decoded arguments, warnings, calldata hash, upper bounds on execution fee and native debit |
| POST `simulate_evm_transaction` | Same EVM fields, separately submitted | Repeats static review and calls an explicitly configured node on one canonical block |

All requests require an allowlisted remote address and one operator
`access_token` header. The dedicated deposit reader has no access. Use
`application/json` with a flat object of strings. No query parameters,
content encodings, extra or duplicate keys, coerced numbers or trailing JSON.
The address limit is 1 KiB and the transaction limit is 72 KiB, including
whitespace. Responses use the existing `code`, `msg`, `data` envelope.
Only a code of 200 with complete data is a report. Invalid inputs return
501, disabled or unusable configuration 509, and unavailable or inconsistent
node responses 515. Check HTTP denials as well. Report fields are strings.

## Receiving

```json
{"family":"XRP","network":"MAINNET","address":"X7CVZEg12VpRRQC7Q4haXEkEtncrsp3zAArbDLm7cg8Ntfr"}
```

This public X-address contains a destination tag of **0**. Never discard an
embedded tag by sharing only the underlying account. The same rule applies
to Stellar M-addresses. TON friendly addresses retain their bounce and
network flags. The nine profiles are EVM, XDC, Bitcoin witness, BCH CashAddr,
TON, XRP, Stellar, Solana and SS58 AccountId32. Exact network names, supported
formats and warning codes are in the
[RC38 address contract](https://github.com/RunlaiDeng/tokencore/blob/febbb4f431116dc66116476904c45b02103fc630/docs/receive-address-review.md).
Many formats cannot distinguish networks. Always confirm the chain and asset
with the recipient. No profile implies a new deposit or withdrawal path.

The browser compares an optional second address literally, case included,
without submitting that copy. With conflicting copies or known examples the
page withholds the QR. At the API level `qrModules` is a square row-major
bit string (black = 1), including a four-module white border. It encodes
only the canonical address. No QR is provided for a zero address, the Solana
system program, or missing XRP tag / Stellar memo checks. The QR itself
does not confirm ownership or add an external memo.

## Transaction review

```json
{
  "chainId": "1",
  "expectedChainId": "1",
  "from": "0x1111111111111111111111111111111111111111",
  "to": "0x2222222222222222222222222222222222222222",
  "gasLimit": "65000",
  "maxFeePerGasWei": "30000000000",
  "maxPriorityFeePerGasWei": "1000000000",
  "valueWei": "0",
  "data": "0x095ea7b30000000000000000000000004444444444444444444444444444444444444444ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff"
}
```

Choose the expected chain independently. The UI does not import it from
pasted JSON. This example decodes to `APPROVE` with a maximum uint256
argument and an execution budget of `1950000000000000` wei. A shared ERC-20
and ERC-721 selector can mean an allowance or a token ID. Verify the contract
separately. Legacy calls use `gasPriceWei` in place of both dynamic prices.
No decimals, price data or contract metadata are inferred. Unknown selectors
stay unknown. The [RC38 EVM contract](https://github.com/RunlaiDeng/tokencore/blob/febbb4f431116dc66116476904c45b02103fc630/docs/evm-transaction-review.md)
lists all fields, ABI profiles and limits. The HTTP input has no nonce or
signing digest. Only the SDK transaction-object overload computes the
type-2 signing hash. No transaction serialization is accepted here.

## Node simulation

Disabled by default. Configure all three variables on the server only.

| Variable | Meaning |
| --- | --- |
| `WALLET_EVM_SIMULATION_ENABLED` | Explicit opt-in with `true` |
| `WALLET_EVM_SIMULATION_CHAIN_ID` | Exact positive decimal chain ID, checked against the request and node |
| `WALLET_EVM_SIMULATION_RPC_URL` | Trusted HTTPS endpoint or literal `http://127.0.0.1:port` for a local node. No userinfo, query or fragment. Loopback refers to the process namespace, including in Docker. |

Use a dedicated node that supports [EIP-1898](https://eips.ethereum.org/EIPS/eip-1898).
Only an explicit simulation sends transaction details to that node. Never
send private calldata to an untrusted provider. The server checks
`eth_chainId`, obtains the latest header, then uses its exact hash with
`requireCanonical=true` for `eth_getBalance` and `eth_call`. There is no
fallback to unpinned reads. The transport does not forward operator
credentials or follow redirects. Limits per service instance are eight
simultaneous simulations, 30 million gas, three seconds per RPC, 1 MiB per
response and 4 KiB of returned call data.

`execution=RETURNED` can include a contract returning false. A structured
eth_call error with code 3 yields `REVERTED` and no revert bytes (the
placeholder is `0x`). Other RPC errors fail closed. Neither outcome predicts
inclusion, token movement, safety or settlement. `budget` compares a single
reported native balance with `valueWei + gasLimit * feeCap`. It excludes
token balances, L1 data fees and other chain-specific charges. State can
change after the reported block, and a node may be wrong.

## Reproduce and test

Wallet consumes [TokenCore RC38](https://github.com/RunlaiDeng/tokencore/commit/febbb4f431116dc66116476904c45b02103fc630).
The [pin file](../gradle/tokencore-candidate.properties) names the exact
archive and all eight JAR/POM digests. Only the core JAR is linked.
The [upstream build](https://github.com/RunlaiDeng/tokencore/actions/runs/52022078783)
passed on Java 21 and 25. All 24 files in the
[RC38 artifact](https://github.com/RunlaiDeng/tokencore/actions/runs/52022078783/artifacts/17940619908)
matched an independent Temurin 21.0.13.1+2 build byte for byte, including
the corresponding source archive. This verifies the build input only.

```sh
./scripts/prepare-tokencore-candidate.sh
./gradlew --no-daemon clean check bootJar
# Optional. Use a local Playwright installation and its Chromium, or set CHROMIUM_EXECUTABLE.
./gradlew verifyWalletReviewBrowser verifyReceiveReviewBrowser
# Optional. Supply an independently verified Geth binary, e.g. 1.17.12.
GETH_EXECUTABLE=/absolute/path/to/geth ./gradlew verifyEvmSimulationGeth
```

The standard suite uses H2 and synthetic HTTP responses. Browser tests use
the same service on a disposable database with a synthetic operator.
The optional Geth check starts a private, ephemeral development chain and
calls the identity precompile with both fee models. It never imports a key or
submits a transaction. No funded network is required.
