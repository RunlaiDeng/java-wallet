# Stellar TESTNET native balance observation (isolated research)

Baseline Wallet `d59d73b57a8433b0948df548a01a025338d773c6`, exact
[TokenCore RC33](https://github.com/RunlaiDeng/tokencore/commit/19f9a11147079fee531ce52b6302fe8daf3d566f).
The existing RC31 and RC33 Stellar candidate branches cover the SDK only.
At this baseline Wallet has neither a native Stellar backend reader nor a
Stellar withdrawal route. This branch adds only test sources and this note:
the prototype controller is an explicitly imported `@TestComponent`, has no
configured reader by default, and is not packaged in a production Boot JAR.
No inventory, endpoint configuration, scheduler, signing, transfer, custody
or deposit behavior is added to production.

## Read boundary

- The only external destination is fixed SDF HTTPS
  `https://horizon-testnet.stellar.org/`; the only fixture destination is an
  explicit literal HTTP loopback port in the test JVM. No destination, issuer,
  asset, network, credentials or method is configurable through the request.
- The test handler is bound to literal loopback and traverses Wallet's existing
  source-IP and operator-token checks. Only one single canonical G-account parameter is accepted; M
  addresses, duplicate parameters, arbitrary queries and wrong networks are
  rejected. No operator credentials are forwarded to the upstream.
- Both upstream requests are GET: the root must identify the exact SDF Testnet
  passphrase, then `/accounts/{G-account}` must identify the same account and
  contain exactly one `native` row. Regular JVM TLS and egress configuration are
  unchanged; no redirects, retries, mainnet provider or endpoint failover.
- The result is a reported total native balance, not spendable balance. Seven
  digits and a nonnegative signed-64-bit stroop count are exact text values.
  Account modification ledger and Horizon's response `Latest-Ledger` are
  distinct. A missing latter field stays null. Both are assertions from the same
  observer; no independent ledger verification or finality is inferred.
- Unavailable, wrong-identity, oversized or malformed responses fail without a
  successful zero balance. Native zero is accepted only when the valid response
  explicitly reports it. No new local wallet, deposit, withdrawal or keys are
  created.

## Reproduce

Use the exact verified RC33 Maven ZIP (SHA-256
`4aeefdc8f972c987f7ba4a2b64ae140d63b1d6b934a2da1bf452d82c2017bfb8`) with
the pinned Gradle wrapper and Java 21:

```sh
./gradlew --offline -PtokencoreCandidateZip=/verified/tokencore-3.0.0-rc.33-maven.zip \
  test --tests '*StellarTestnetHorizonHttpTest'
./gradlew --offline -PtokencoreCandidateZip=/verified/tokencore-3.0.0-rc.33-maven.zip \
  check bootJar
```

Normal runs of this research suite use only loopback. In an isolated approved egress environment,
`WALLET_STELLAR_RESEARCH_LIVE=1` and
`--tests '*StellarTestnetHorizonHttpTest.explicitReadOfPublishedSdfTestnetAccountThroughResearchHttp'`
opt in to reading a single public sample from SDF, using normal JVM TLS.
A TESTNET reset can remove or change that sample; no attempt is made to create,
fund or recreate it. A transport error is not a proof that an account is empty.

The published example account
`GDI73WJ4SX7LOG3XZDJC3KCK6ED6E5NBYK2JUBQSPBCNNWEG3ZN7T75U`
was independently retrieved via ordinary authorized system egress on
2026-12-26. The SDF root reported `Test SDF Network ; September 2015`;
the account response reported `10000.0000000` XLM and account modification
ledger `5731099`. One response explicitly carried `Latest-Ledger: 6452943`.

The separate opt-in test also passed (one test, no failures or skips) at
approximately 12:42 UTC on 2026-12-26, through the authenticated Wallet
loopback handler and then SDF over ordinary HTTPS egress and JVM system trust:

```text
Public Horizon TESTNET read: stroops=100000000000, xlm=10000.0000000, accountLastModifiedLedger=5731099, horizonLatestLedger=6453059
```

In this environment a direct no-proxy curl separately failed DNS before HTTP;
no production proxy, trust-store configuration, or transport was changed.
These are observations of a public test account, not a spendable-balance,
submission, settlement, synchronization, or production-capability claim.

The local production Boot JAR did not contain any of the research classes.
It contained exactly `BOOT-INF/lib/tokencore-3.0.0-rc.33.jar` (SHA-256
`f8a242daddbe6540745e7f361b66754caa220c726654bb5723558c72fdac519b`).

Official references: [Horizon TESTNET endpoints](https://developers.stellar.org/docs/data/apis/horizon),
[retrieve an account](https://developers.stellar.org/docs/data/apis/horizon/api-reference/retrieve-an-account),
[public account example](https://developers.stellar.org/docs/data/apis/horizon/api-reference/list-all-accounts),
[response ledger semantics](https://developers.stellar.org/docs/data/apis/horizon/api-reference/structure/consistency),
and [signed int64 asset precision](https://developers.stellar.org/docs/learn/fundamentals/stellar-data-structures/assets).
The [Stellar indexer guidance](https://developers.stellar.org/docs/data/indexers)
also notes planned Horizon deprecation; this experiment does not select a
production provider or impose a long-term Horizon dependency.
