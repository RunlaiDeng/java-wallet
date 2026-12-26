# Wallet 3.0 delivery gates

The service is a developer candidate, not an OKX-equivalent wallet, custody
certification or a stable 3.0 release. The last completed baseline before
this review (`f2027359c9ea098541750d216aa20bc6757ef1e2`) ran
[official CI](https://github.com/RunlaiDeng/java-wallet/actions/runs/51442173537):
202 standard tests and 40 independently reported MySQL tests passed; the
compiled-JAR / MySQL smoke checks also passed. These are local, disposable
fixtures, not a real payment or live-chain audit. The previous RC26 default-branch baseline `5ef96de43df5ff4fc6c1333574bc8626327b8145`
passed [independent verification](https://github.com/RunlaiDeng/java-wallet/actions/runs/51462565963):
218 standard and 40 MySQL tests, compiled-JAR history/authorization and
dual-JVM configuration recovery. All three administration pages also passed
the real Chromium fixture. The previous separate RC27 consumer candidate added that
entire exact baseline to the previously verified [RC27 recovery
candidate](https://github.com/RunlaiDeng/java-wallet/commit/8a90608a9bfa4036df96c4d984c75d1fa3eeaf99)
using the same unpublished upstream artifact, without promoting the master
pin or enabling new chain routes. The subsequently combined RC27 research
[c8b06b3](https://github.com/RunlaiDeng/java-wallet/commit/c8b06b390b2eb347df5f7c20442e11ceff823abd)
passed [official CI](https://github.com/RunlaiDeng/java-wallet/actions/runs/51475388639)
with 240 standard tests and 40 MySQL tests plus the compiled-JAR smoke gates.
The [historical RC28 adaptation](RC28_CONSUMER_RESEARCH.md) passed
[official wallet CI](https://github.com/RunlaiDeng/java-wallet/actions/runs/51478362947)
(243 standard and 40 real MySQL tests), but its upstream key lifecycle
defects make it unsuitable for deployment. The independently tested [RC30 consumer adaptation](RC30_CONSUMER_RESEARCH.md)
was fast-forwarded to default development source at
[e6b5a95](https://github.com/RunlaiDeng/java-wallet/commit/e6b5a9528478d557cc73e60eda13911f8a5b09a3).
Its [isolated CI](https://github.com/RunlaiDeng/java-wallet/actions/runs/51485715059)
passed 248 standard and 40 real MySQL tests; the separate
[master CI](https://github.com/RunlaiDeng/java-wallet/actions/runs/51487293141)
independently reproduced the pin and passed 248 standard and 40 real MySQL
tests with zero failures or skips. It keeps research observations default-disabled
and rejects ambiguous existing HSM address selection. Source promotion is
not a stable release, production deployment, or activation of extra chain
operations. The [RC31 dependency adaptation](RC31_CONSUMER_RESEARCH.md)
retains all existing route guards and exercises the new Stellar M-address
SDK on Wallet's classpath, not a new backend Stellar route. The
[RC32 dependency adaptation](RC32_CONSUMER_RESEARCH.md) preserves those
routes and keeps XRPL NetworkID signing offline and out of the backend. The
[RC33 dependency adaptation](RC33_CONSUMER_RESEARCH.md) adds no Stellar
account-creation route or other backend capability. The
[RC34 dependency adaptation](RC34_CONSUMER_RESEARCH.md) adds no Bitcoin
address-generation, transaction or withdrawal route. The
[RC35 dependency adaptation](RC35_CONSUMER_RESEARCH.md) keeps the SS58
AccountId32 codec offline and out of Wallet routes. The
[RC36 dependency adaptation](RC36_CONSUMER_RESEARCH.md) keeps XDC
public address formatting offline and out of Wallet routes. The
[RC37 dependency adaptation](RC37_CONSUMER_RESEARCH.md) keeps TON
public address formatting offline and out of Wallet routes.

[RC38](WALLET_REVIEW.md) now exposes the keyless receive-address profiles
and EVM call review to authenticated operators, plus explicit read-only
simulation on a configured node. The previous RC35–37 entries describe their
historical scope. The new checks do not add wallet creation, custody, deposit
or withdrawal routes. They are separate from the operational inventory below.

## Implemented routes versus verified operation

| Surface | Current backend / verified scope | Remaining boundary |
| --- | --- | --- |
| Gateway and operations | Spring Boot 4.2 / JDK 21, OpenAPI, preconfigured operator authentication and IP allowlist, no default accounts, explicit deposit-reader role, restricted withdrawal-policy administration, audit and monitoring. H2 HTTP and compiled-JAR / MySQL checks. | Separate scoped operational roles, credential rotation and lifecycle, browser and proxy hardening, load/abuse and independent security testing. |
| Asset catalog and addresses | Authenticated per-chain capability inventory and configured symbol pairs; legacy address paths for BTC, BCH, BSV, LTC, DASH, DOGE, ETH, TRON, EOS and FIL. Tested inventory and SDK compatibility, not all address paths end-to-end. | Each chain needs actual address/key/network vectors, backend integration and custody policy. Solana SDK fixtures do not enable wallet address creation or custody; TON, Cardano and other catalog entries do not imply integration. |
| Read-only chain data | BTC and ETH balance, hash detail and fee routes. Local RPC/ABI fixtures exercise relevant native and token cases; observed EVM receipt success/value/fees are distinguished. | The [joint nonproduction observation research](JOINT_NATIVE_OBSERVATION_RESEARCH.md) separately declares default-disabled [Solana native lamports](SOLANA_NATIVE_OBSERVATION_RESEARCH.md) (local fixtures only; public testnet not verified) and [Osmosis testnet native bank balance](OSMOSIS_NATIVE_OBSERVATION_RESEARCH.md) (historical RC27 public synthetic zero read, not fresh RC30 public validation). Neither enables generic balance, wallet, custody or payments. Address-history v1 currently uses a fixed public BlockCypher BTC/ETH main route plus configured RPC detail. Repeated references are merged before applying the result limit; Ethereum IDs are normalized for JSON-RPC. It is not a network-agnostic indexed history and does not fetch further index pages. Independently test network-specific history, tokens, finality, fees and provider failures. |
| Deposit scan and delivery | ETH, Omni, TRON, watch-only import scheduler stages. Local replay/correlation/amount fixtures. Native UTXO scan is implemented but not scheduled. Explicit ACK (opt-in) is tested through real MySQL and restart; it is delivery, not proof of finality. | Verify configured networks with isolated nodes and then testnet, durable event identity across workers, fork/reorg reconciliation, backfill checkpointing and actual consumer idempotency. |
| Outbound and signer | Declared native withdrawals for BTC, LTC, DASH, DOGE, ETH and TRON; legacy BCH/BSV withdrawals and collection hard-blocked before key/node access; Omni/ERC-20/TRC-20 token paths. Optional durable EVM and TRON bookkeeping; EVM receipt observation; synthetic signer/unsigned-construction and MySQL replay/rollback fixtures. Keystore/HSM HTTP controller is disabled by default; external signer fallback is off. | No live signer, funded wallet or payment test. Native typed BCH adapter is not integrated ([gates](BCH_3_0_MIGRATION.md)); EVM gateway is legacy gas-price only. Core signature support alone does not change these routes. Verify full signer hardware/authorization, idempotency, intent isolation and ambiguous submission recovery; no production claim. |
| History and observability | Local history uses stored rows, while authenticated sync metrics measure stage returns/errors. Historical dashboard uses aggregated counts, not balances. | All three administrator history pages use bounded database queries with exact IDs and amounts. Their three deprecated full-array compatibility APIs still load full tables; migrate remaining external clients without silently truncating older responses. Verify availability under representative production volume, alerting, and backup/restore recovery. |

## Acceptance before expanding support or releasing

- [ ] **Exact dependency.** The current development source uses the
  SHA-pinned, unpublished TokenCore RC38.
  Before changing that pin or releasing, reproduce the approved upstream source
  and exact Maven artifacts, check all checksums and the nested JAR, dependency
  graph, licensing and existing wallet linkages; independently rerun tests and
  packaged-JAR / MySQL gates. No changing the version label alone.
- [ ] **Isolated per-chain application acceptance.** Require chain/network and
  address validation, read-only balances/transaction data, scan and replay,
  units and fee rules, signer policy, disabled defaults and explicit operator
  recovery paths. Test each advertised backend capability on a disposable node
  and an appropriate testnet before claiming it. A catalog or SDK primitive is
  never evidence of wallet-wide chain support. Post-quantum library primitives,
  if available separately, do not make existing ECDSA/EdDSA chains resistant.
- [ ] **State and recovery acceptance.** Stage schema migrations in a backup
  copy, test old/new DB compatibility, restore and reconcile histories and
  durable ledgers after interrupted deployments, provider failures, concurrency
  and reorgs. Configuration initialization has its own independent-JVM
  [concurrency and interrupted-startup CI gate](MODERNIZATION.md#atomic-configuration-bootstrap-and-restart); it does not
  establish general cluster safety or backup/restore acceptance. Do not mix modes with unresolved rows. See
  [deposit delivery](DEPOSIT_DELIVERY.md) and [outbound migrations](OUTBOUND_SAFETY.md).
- [ ] **Controlled deployment acceptance.** Local Compose starts on host
  loopback with private database; scheduler, withdrawal, keystore and key export
  switches remain disabled. Before any production service, review least-privilege
  accounts, secrets and backups, network egress, TLS/ingress, monitored capacity,
  scoped signer access, incident procedures and independent security findings.
  Perform deliberate staged acceptance; existing CI never deploys.

The gates above are still open at the project level. A repaired isolated bug,
a successful build or passing one gate for one chain is not approval to activate
funded operations or mark the whole wallet as stable.
