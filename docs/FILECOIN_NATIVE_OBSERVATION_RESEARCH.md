# Filecoin native actor balance observation — Calibration research

This isolated candidate starts at wallet master
`c3a6d37f8afa28cd2e5fbc273b41c623ca407d4d` and keeps the exact RC30 core
artifact and all existing dependencies. It adds **one** default-disabled
read-only route. It does not change the legacy Filecoin address-creation
path or enable generic Filecoin balance, transaction detail, fee lookup,
deposit scanning, withdrawals, Filecoin mainnet, token/FEVM contract
queries, custody, wallet signing or broadcasting.

## Current protocol evidence and limits

- [Filecoin Calibration network](https://github.com/filecoin-project/testnet-calibration):
  fixed public HTTPS JSON-RPC endpoint
  `https://api.calibration.node.glif.io/rpc/v1` and EVM chain ID 314159.
  [GLIF node documentation](https://node.glif.link/filecoin-rpc) documents
  the public RPC. The independent [earlier SDK read-only
  evidence](https://github.com/RunlaiDeng/tokencore/tree/358fbd58f1be512cf3609040f0db6386f2ef1e48)
  confirmed `calibrationnet` and `0x4cb2f` on December 23, 2026 UTC;
  that was not a native balance query.
- [Lotus current changelog](https://github.com/filecoin-project/lotus/blob/master/CHANGELOG.md)
  documents v1.39.2 and the v1.35.0 change assigning typed
  ErrActorNotFound code 11 (the historic code 3 is ambiguous with an
  execution revert). [Typed error](https://github.com/filecoin-project/lotus/blob/v1.39.1/api/api_errors.go)
  and [StateLookupID implementation](https://github.com/filecoin-project/lotus/blob/v1.39.1/node/impl/full/state.go)
  distinguish the actual actor-not-found error from node/load errors.
- [Lotus Chain API](https://lotus.filecoin.io/reference/lotus/chain/) and
  [State API](https://lotus.filecoin.io/reference/lotus/state/) specify
  ChainHead's CID key and height, StateLookupID and StateGetActor with a
  tipset-key parameter, and the actor's Code, Head, Nonce and string Balance.
  [Filecoin address specification](https://spec.filecoin.io/appendix/address/)
  defines address protocols/checksums and network prefixes.

The endpoint requires the existing operator access token/IP whitelist;
the specialized deposit-reader role cannot call it. Exactly one
`address` query parameter is accepted. The actual RC30 library validates:

- canonical unpadded `t1` protocol-1 addresses (20-byte payload),
- canonical `t3` protocol-3 BLS encodings (48-byte payload; no assertion
  of BLS curve membership, private-key possession or spendability),
- ordinary canonical `t410f` delegated EAM addresses (20-byte payload;
  RC30 rejects masked actor-ID, null and reserved low/precompile ranges).

Wrong checksum/network, padded/noncanonical spelling, 0x addresses,
t0/t2, arbitrary delegated t4 and other namespaces are rejected.
This restricted scope is not a general Filecoin address resolver.

The closed service calls only `Filecoin.StateNetworkName`,
`eth_chainId`, `Filecoin.ChainHead`, `Filecoin.StateLookupID`, and
(if the lookup succeeds) `Filecoin.StateGetActor`. Identity must match
both exact `calibrationnet` and `0x4cb2f` before requesting the head or
account. The lookup and actor read carry exactly the same nonempty
unique canonical block CID tipset key from the configured node; this
does not leave either read as unqualified "latest". Returned actor links
must be canonical CIDv1, actor nonce unsigned 64-bit and balance a
canonical non-negative integer decimal string. The application imposes
a defensive magnitude limit of 256 bits, not a claim about Filecoin's
protocol maximum. The result preserves exact attoFIL and display FIL
as strings, using the native 18-digit exponent; no floating point.

A successful actor lookup and actor response yields
`ACTOR_OBSERVED`, an ID and the exact balance. Only an exact typed
`StateLookupID` error (code 11, message `actor not found`) yields
`ACTOR_NOT_FOUND`, with **null** ID, integer amount and display amount.
An HTTP error, generic RPC error, null result, wrong/old error code,
inconsistent chain or missing actor after successful lookup does not
establish absence or zero. It fails closed with API code 515. An actor
with a genuine reported balance of zero is distinct from an absent
actor.

`referenceTipsetCids` record the request anchor.
`referenceTipsetHeight` is the selected head's own reported height
when present, with `NODE_REPORTED_REFERENCE`; absent/null height is
`UNAVAILABLE` and null. A malformed height fails. Neither the anchor,
height, actor ID nor balance is independent finality/consensus proof,
actor execution height, wallet ownership, available/spendable balance
or independent state proof. The configured node is trusted for these
reports.

## Configuration and route

The service is explicitly disabled by default:

```sh
WALLET_FILECOIN_OBSERVATION_ENABLED=false
WALLET_FILECOIN_OBSERVATION_RPC_URL=
WALLET_FILECOIN_OBSERVATION_NETWORK=
WALLET_FILECOIN_OBSERVATION_CHAIN_ID=
```

For explicit nonproduction observation only, the accepted name and
chain ID are `calibrationnet` and `314159`. The only public RPC is
the above exact HTTPS endpoint (port 443, path /rpc/v1), using the
ordinary trusted JVM TLS/proxy configuration. One explicit
`http://127.0.0.1:<port>/rpc/v1` local fixture is also accepted; it
always uses a direct local connection, and its response is labeled
`LOCAL_CALIBRATION_FIXTURE`. No user-chosen host, RPC method,
user information, query, fragment, alternate network or redirect is
accepted. Calls have per-call deadlines (3 s local, 12 s public)
and a combined observation deadline (9 s local, 35 s public),
with no retry or redirect. JSON-RPC responses require the exact
generated ID and version, no duplicate/trailing fields, exactly one
result/error, bounded bodies (64 KiB normally, 1 MiB for head).
Provider details are not exposed to callers and operator credentials
are not forwarded to the provider.

`GET /block_chain/v1/get_filecoin_native_balance?address=<address>`
returns a no-store envelope. Unknown/malformed observations are not
balance records. Chain capabilities report only
`filecoinNativeBalanceObservation` on FILECOIN; other entries report
NOT_APPLICABLE. DISABLED/MISCONFIGURED/CONFIGURED flags merely inspect
configuration and are not live network verification. Generic chain
balance/transaction/fee, withdrawal and deposit statuses are unchanged.

## Acceptance

All standard/CI checks use only controlled synthetic fixtures and never
make public queries through this route. The independent test class
`FilecoinNativeObservationHttpTest` drives the real authenticated Spring
HTTP route, H2 and a bounded loopback RPC. The existing real MySQL/JAR
acceptance independently checks the default-disabled configuration and
restricted reader. No address, deposit or withdrawal row is created
by observation.

The keyless public fixture is derived by taking the first 20 bytes
(`cd5cecf0165ab2c5eaa6022aa60e61dbcb0126e3`) of SHA-256 of the UTF-8 label
`java-wallet Filecoin Calibration lookup research only: public synthetic payload 2026-12-24`,
then adding the protocol-1 checksum:
`t1zvooz4awlkzml2vgaivkmdtb3pfqcjxdgiavsfq`. No private key was
created. The explicit `verifyFilecoinPublicObservation` task is not
part of CI or normal tests and only queries this address through the
actual authenticated wallet route; it accepts only typed absence
with no synthetic balance, no unknown actor data and zero wallet
rows.

On December 24, 2026 at 02:29:52 UTC, one explicit public attempt
was made using the actual authenticated wallet route, the fixed GLIF
HTTPS endpoint, the ordinary environment HTTPS proxy, and the existing
trusted system Java CA store (TLS and hostname checks remained on).
The route returned API code **515** and the opt-in fixture failed.
There is **no verified public actor status, balance or tipset height**
from this candidate. The provider-specific reason was not established;
the public request was not repeated and the implementation was not
loosened to guess absence or accept an unverified result. Historical
SDK network identity evidence does not change this result.

Local acceptance on the exact isolated tree completed:
`check bootJar verifyAdminDepositBrowser`, 259/259 JUnit tests in
57 suites (11 Filecoin route tests, no failures/skips) and real Chromium
with authenticated H2-backed wallet management/pagination. All 195
nested runtime dependencies in the packaged wallet match the prior
RC30 wallet byte for byte, including core JAR SHA-256
`d3349e469256549b8acf0cc591df58266b28e271a046a42b84901f575d83f2da`.
No stable release, production activation or public network acceptance
is implied.
