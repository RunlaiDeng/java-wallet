# Joint Solana and Osmosis nonproduction observation research

This document records the original RC27 research baseline and its historical
network/test evidence. The [historical RC30 development source](RC30_CONSUMER_RESEARCH.md)
preserves these defaults and routes without treating historic public-network
checks as fresh RC30 evidence.

The original isolated integration combined two independently verified research
commits, with the same exact unpublished TokenCore RC27 consumer
baseline. The two former branches and then-default RC26 wallet branch
were not changed during that research.

- [Solana native lamports research](https://github.com/RunlaiDeng/java-wallet/commit/c13140fe14f9f9287b904eed71ce1d7b4e1978a7):
  actual authenticated HTTP/H2/SDK loopback fixture and independent
  CI 226 standard + 40 MySQL passed. Public Solana test network was
  not verified; the earlier direct lookup failed DNS. No successful
  Solana public testnet or production claim.
- [Osmosis testnet native bank balance research](https://github.com/RunlaiDeng/java-wallet/commit/b3c981bbd9aa6b24c675c7a92204f35b10e548db):
  actual authenticated HTTP/H2/SDK loopback fixture and independent
  CI 227 standard + 40 MySQL passed, plus actual wallet HTTP against
  official `osmo-test-5` with a synthetic unfunded public address,
  zero native `uosmo`, exact OSMO display, and unavailable balance
  response height. This is not a funded operation.
- Shared [fixed RC27 consumer candidate](https://github.com/RunlaiDeng/java-wallet/commit/b6b1c5601e2183ba5e3ac14ab4e2ec4464f5dcdc)
  uses upstream source 3188d29 and exact Maven archive SHA-256
  `522a8ed5258f8121225895bf4e9541e20a4710033158d5b9c43348185fb7b4d2`.
  No new module, signer, gateway dependency or build pin is added.

## Separate routes, settings, and capabilities in one wallet process

| | Solana | Osmosis |
| --- | --- | --- |
| Authenticated endpoint | `GET /block_chain/v1/get_solana_native_balance?address=...` | `GET /block_chain/v1/get_osmosis_native_balance?address=...` |
| Default | `wallet.solana-observation.enabled=false` | `wallet.osmosis-observation.enabled=false` |
| Input | one canonical 32-byte Base58 public address | one canonical 20-byte `osmo` Bech32 public account |
| Network identity | explicit full nonproduction genesis, fixed trusted official test endpoint or literal loopback | explicit `osmo-test-5`, exact official test LCD or literal loopback |
| Native amount | exact unsigned-64 lamports and SOL (nine decimal places) | exact nonnegative Cosmos 256-bit `uosmo` string and OSMO (six decimal places) |
| Context | node-reported slot, `finalized` requested, not independently proven | bank response's own height string when supplied, otherwise explicit null/UNAVAILABLE |
| Capability inventory | `solanaNativeBalanceObservation` on SOLANA only | `osmosisNativeBalanceObservation` on COSMOS only |

The separate configuration/transport implementations and their original
HTTP tests are retained byte-for-byte. Routes do not share a network URL,
account format, amount parser, chain identity, state or fallback.
An operator can enable either, both or neither in an isolated
test instance. A disabled, misconfigured or identity-mismatched route
does not trigger the other protocol. Only the fixed read methods are
available; callers cannot supply a destination, chain, commitment,
denomination or credential. Ordinary generic `get_address_balance`
remains unsupported for SOLANA and COSMOS; these are distinct research
routes. All address creation, withdrawal, scan, token, signer, custody,
transaction and payment flags remain unchanged. Neither setting enables
existing wallet or fund operations. `liveVerification: NOT_PERFORMED`
remains the inventory contract, indicating no live health check from
that route. See each prior research document for exact protocol and
source boundaries.

The combined test `JointNativeObservationHttpTest` uses the real
authenticated Spring/H2 service and two separate closed loopback
protocol fixtures in the **same JVM**. It exercises both simultaneously
and independently, explicit disable/misconfiguration of one while the
other is enabled, each upstream identity mismatch without fallback,
exact large but synthetic balance/height/slot values, cross-protocol
address/parameter rejection, restricted reader/IP checks, and unchanged
wallet tables. No credentials are forwarded and no wallet operation
is performed. Both unchanged individual test suites continue to run. The combined
local build completed 240 standard tests (including the six new joint,
seven Solana and eight Osmosis actual HTTP tests), and the real Chromium
three-page administrator regression. This is not a live network
certification; existing MySQL/deployment/signer gates remain separate.

The unchanged opt-in public Osmosis fixture was also repeated on the
joint tree on December 24 at about 00:41 UTC, through the actual
authenticated wallet HTTP endpoint and normal trusted HTTPS connection.
It again returned `chainId=osmo-test-5`, `denom=uosmo`,
`amountBaseUnits=0`, `displayAmount=0.000000`, and
`blockHeight=null`, `heightStatus=UNAVAILABLE`,
`source=OFFICIAL_TESTNET_LCD` for the same synthetic zero-balance
address, with no wallet rows. Solana public testnet was not repeated
or verified in this joint candidate. No test funds were requested.

The normal official compiled-JAR/MySQL smoke checks both routes
disabled at the same time, and each capability not applicable to
the other chain. Existing browser/history/recovery tests remain.

For independent protocol references/configuration see
[Solana](SOLANA_NATIVE_OBSERVATION_RESEARCH.md) and
[Osmosis](OSMOSIS_NATIVE_OBSERVATION_RESEARCH.md). Do not infer Solana live
acceptance from Osmosis live evidence or vice versa. The original joint research candidate stayed separate from the then-default
RC26 branch and the original RC27 consumer. Its default-disabled capabilities
were later carried into the RC30 developer source, not a stable release, deployment,
mainnet test, custody provider or implementation of all chains.
