# Isolated public read conformance, Wallet RC32

Observed 2026-12-26 UTC against Wallet master
`451a03ac81d7759dba32b52df858ace102eadd86` and the verified unpublished
TokenCore RC32 from `1c49ea7cb6e25d68043e5d14c8614bd998d55149`. The Maven ZIP
SHA-256 matched Wallet's pin:
`6fa384b4c71eb62f9b2de0464b6295db37ed0bed46db28063132470d743cb08d`;
the Core JAR SHA-256 matched
`7d1c6e28c879446602c6238fc4ab68ec00f48b40151425c0a384b98576dac961`.

## Ethereum ERC-20: authenticated Wallet path verified

- On Ethereum mainnet, the provider's [public RPC](https://ethereum.publicnode.com/)
  reported chain ID `1`; the [Circle-published USDC](https://developers.circle.com/stablecoins/usdc-contract-addresses)
  contract was `0xa0b86991c6218b36c1d19d4a2e9eb0ce3606eb48`.
- The [Uniswap V3 factory](https://developers.uniswap.org/docs/protocols/v3/deployments/v3-ethereum-deployments)
  at `0x1f98431c8ad98523631ae4a59f267346ea31f984` returned
  `0x88e6a0c2ddd26feeb64f039a2c41296fcb3f5640` for USDC/WETH
  (`0xc02aaa39b223fe8d0a0e5c4f27ead9083c756cc2`), fee tier 500. This is
  a public pool contract, not a Wallet-owned account.
- Two raw reads at block **26,713,084** checked hash
  `0xa1fa44f1222d56eda4f4c4f9088abab1101a3b89b9c2ec8b68db68b0eabaa36e`
  unchanged and the balance was **9,295,538,757,571** base units.
  The token returned precision 6. Two `pending` calls around the
  authenticated Wallet v1 `get_address_balance` call agreed with
  Wallet's **9,295,538.757571 USDC**, also equal to the pinned raw value.
- Wallet itself requests **pending**, not the recorded block. The pinned
  comparison is external and uses the same provider; it is not evidence
  of independent chain identity, finality, settlement, or a multi-provider
  consensus. On a later run a moving balance can fail the bracket check,
  and an old historical block may no longer be available at a public endpoint.
  Do not change Wallet's routing or historical-availability policy to force
  this check to pass.

## Solana Devnet: public node observed, Wallet live access not passed

- Independent genesis pin
  `EtWTRABZaYq6iMfeYKouRu166VU2xqa1wcaWoxPkrZBG` from the
  [Solana Labs SDK source](https://github.com/solana-labs/solana/blob/master/sdk/src/genesis_config.rs)
  matched the [official Devnet endpoint](https://solana.com/developers/docs/references/clusters)
  at `https://api.devnet.solana.com/` through the normal environment's
  configured HTTPS egress.
- The [public System Program](https://solana.com/developers/docs/references/terminology)
  `11111111111111111111111111111111` returned **1 lamport** at context slot
  **537,233,289** with `finalized` requested. A separate official
  `getAccountInfo` request with `minContextSlot=537233289` and the same
  commitment returned **1 lamport**, executable and owned by the Native
  Loader, at slot **537,233,301**. That is an at-or-after comparison,
  not an exact historical-state read or independently verified finality.
- The actual authenticated Wallet endpoint returned application error
  **515** in the isolated computer. A direct no-proxy lookup failed DNS
  resolution there. The ordinary JVM HTTPS client reached the exact same
  official URL and matched genesis. Do not interpret the Wallet result as
  zero or an official Devnet outage. The current Wallet transport's direct-only
  behavior, host allowlist, TLS checks, timeouts and default-disabled route
  remained unchanged.

## Reproduce

Start in the isolated checkout using the repository's pinned Java 21 and
Gradle wrapper. Use the local, separately verified unpublished RC32 Maven ZIP
and no production database or wallet credentials:

```bash
./gradlew --offline -PtokencoreCandidateZip=/path/to/verified/rc32-maven.zip \
  test --tests '*Erc20ObservedBalanceEntryTest' --tests '*SolanaNativeObservationHttpTest'

./gradlew --offline -PtokencoreCandidateZip=/path/to/verified/rc32-maven.zip \
  verifyPublicErc20Observation

./gradlew --offline -PtokencoreCandidateZip=/path/to/verified/rc32-maven.zip \
  verifySolanaPublicObservation
```

The two explicit public checks may use the operator's ordinary trusted JVM
HTTPS/TLS settings when the environment requires them. Only the independent
Solana probe uses those settings; the Wallet Solana route continues to block
proxy use. A successful public node probe is not a successful Wallet probe.
Both fixtures start localhost-only Wallet processes with disposable H2 and
disable scheduling, withdrawals, hot address creation and key operations.
The fixtures use synthetic local authentication and no real credentials,
transfer, faucet, signing or broadcast. The focused local test reports were
**3/3 ERC-20 and 7/7 Solana**, zero failures or skips. The two public tasks
are opt-in and are not part of test or CI. No new production route, release
or deployment was created.
