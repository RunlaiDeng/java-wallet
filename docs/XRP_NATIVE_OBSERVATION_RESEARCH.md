# XRP native AccountRoot balance observation — XRPL Testnet research

This independent candidate starts from wallet default development source
`c3a6d37f8afa28cd2e5fbc273b41c623ca407d4d` with the exact pinned RC30
module and all current dependencies. XRP previously appeared in the
capability catalog but had no implemented native balance, generic
address creation, fee/hash query, scanning, custody or withdrawal route.
This adds one opt-in read observation only. No Filecoin research changes,
mainnet support, XRPL account creation, tag-based credit, IOU/MPT balances,
DEX/AMM, deposits, spending, signing, broadcasting or funding are included.

## Verified protocol sources

- [Latest xrpld release 3.5.0, December 4, 2026](https://github.com/XRPLF/xrpld/releases)
  and [current public test network endpoints](https://xrpl.org/docs/tutorials/public-servers).
  The Ripple-operated Testnet JSON-RPC endpoint is
  `https://s.altnet.rippletest.net:51234/`; the public server is expressly
  not intended for sustained or business use. No fallback to any other host.
- [Network ID table](https://xrpl.org/docs/references/protocol/transactions/common-fields#networkid-field)
  names Mainnet 0, Testnet 1 and Devnet 2; [XRPL node configuration](https://xrpl.org/docs/infrastructure/configuration/connect-your-xrpld-to-the-xrp-test-net)
  explains that the network ID config alone is not a hard consensus boundary.
- [Server info](https://xrpl.org/docs/references/http-websocket-apis/public-api-methods/server-info-methods/server_info)
  describes node state, reported network ID and latest validated ledger;
  [account_info](https://xrpl.org/docs/references/http-websocket-apis/public-api-methods/account-methods/account_info)
  describes reading an account relative to a chosen ledger hash.
- Exact released [3.5.0 AccountInfo handler](https://github.com/XRPLF/xrpld/blob/3.5.0/src/xrpld/rpc/handlers/account/AccountInfo.cpp)
  includes account ID in typed missing-account result. [3.5.0 ledger helpers](https://github.com/XRPLF/xrpld/blob/3.5.0/src/xrpld/rpc/detail/RPCLedgerHelpers.cpp)
  attach hash/index and validated status to the ledger result, including
  this account-missing case. [Typed account-not-found code 19](https://github.com/XRPLF/xrpld/blob/3.5.0/include/xrpl/protocol/ErrorCodes.h)
  and [standard error envelope](https://xrpl.org/docs/references/http-websocket-apis/api-conventions/error-formatting)
  distinguish protocol absence from generic errors.
- [AccountRoot](https://xrpl.org/docs/references/protocol/ledger-data/ledger-entry-types/accountroot)
  defines its Balance as a string of drops; [native currency format](https://xrpl.org/docs/references/protocol/data-types/currency-formats)
  defines 1 XRP = 1,000,000 drops and maximum native amount 10^17 drops.
- [XRPL addresses](https://xrpl.org/docs/concepts/accounts/addresses) and
  [destination tags](https://xrpl.org/docs/concepts/transactions/source-and-destination-tags)
  distinguish protocol classic AccountIDs from transport X-addresses and
  customer/payment routing tags.

The independent historical [RC27 public-network research and original
response evidence](https://github.com/RunlaiDeng/tokencore/tree/358fbd58f1be512cf3609040f0db6386f2ef1e48/docs/research/rc27-xrp-readonly-2026-12-23)
observed HTTP 200 on this exact endpoint on December 23, 2026 UTC,
at 22:45–22:47: xrpld 3.5.0, network 1, full state, validated ledger
739288, age 3s, quorum 5. An independent keyless classic ID returned
actNotFound/19 with the exact validated hash/index and echoed request;
sending the native RPC a tagged T address returned actMalformed/35.
This confirms the earlier protocol response shape and why the wallet
must resolve an untagged T address to classic before reading. It is
not new RC30 wallet public-acceptance evidence, and did not return a
funded balance.

## Scope, validation and operational contract

The only input to
`GET /block_chain/v1/get_xrp_native_balance?address=<account>`
is one canonical classic `r` account address or one untagged canonical
test-network `T` address, checked using the actual fixed RC30 SDK.
Classic addresses are **network-neutral**; they neither establish nor
select a network. They are looked up only on the explicitly configured
Testnet. T addresses also designate the non-mainnet address family, not
a specific chain ID. Mainnet X-addresses, all embedded destination tags
(including zero and maximum unsigned 32-bit), malformed encodings,
wrong checksum and every extra or duplicate parameter are rejected
before querying the node. A destination tag does not identify a distinct
AccountRoot; returning aggregated balance for a tagged recipient would
be misleading. This endpoint deliberately does not accept tagged
addresses or calculate tag-level balances.

The existing operator bearer/IP authorization applies; the dedicated
deposit ACK reader is denied. No-store replies, never an arbitrary
client-selected RPC, network, ledger or node credentials. The only
server-side public destination is the above exact HTTPS host and port
51234 at root path; the other permitted source is literal
`http://127.0.0.1:<explicit-port>/`, a local synthetic fixture. The latter
uses direct local connections only and is separately labeled. Public
requests use ordinary trusted JVM TLS/hostname and proxy settings. No
redirects or retries. Each response is bounded to 64 KiB without
duplicate JSON fields or trailing JSON. Per-call deadlines are 3 s local
and 12 s public; combined budget 5 s local and 20 s public.

The service uses the documented XRPL HTTP format (one fixed method and
one parameter object, API v2):
1. `server_info` must return success, exact integer network ID 1, a
   synced reported state (full/validating/proposing), nonzero validation
   quorum, and a recent validated ledger hash and nonzero unsigned
   32-bit index. Reported age must be a nonnegative integer no older
   than 120 seconds. Amendment-blocked, closed-only, wrong/absent
   identity, ambiguous, forwarded/Clio, expired-validator warnings or
   load-warning responses fail closed.
2. `account_info` receives that exact hash, the canonical classic
   account and API v2. It must return matching hash/index and
   `validated: true`, not a current ledger. A valid success contains
   the same Account, AccountRoot entry type, and canonical nonnegative
   decimal integer Balance bounded by the native protocol maximum.
   No implicit conversion from token/object or number to XRP.
3. Only a typed `actNotFound` / numeric 19 result for the exact account,
   same validated hash/index, and a matching echoed account_info request
   is interpreted as `ACCOUNT_NOT_FOUND`, with **null** amount and
   display amount. An actual reported existing zero is different. An
   error without validated reference or account correlation, including
   lgrNotFound, malformed or generic errors, fails closed (code 515).
   Missing/malformed height, hash or validation status are not inferred.

The response reports exact base-unit drops and six-decimal XRP strings,
the classic account, input type, status, explicit AccountRoot native
balance scope, ledger hash/index, reported validated flag and selection
age. This is one trusted service's reported data, not an independently
verified UNL/consensus proof or spendable funds. Reserve, fees, other
obligations, queued transactions and tags are not subtracted or calculated.
Testnet history can reset, so an observation is not a promise of continued
existence or a production balance.

Default configuration:

```sh
WALLET_XRP_OBSERVATION_ENABLED=false
WALLET_XRP_OBSERVATION_RPC_URL=
WALLET_XRP_OBSERVATION_NETWORK_ID=
```

Explicit research configuration alone does not contact the network.
A valid Testnet configuration requires network ID string `1`. All
existing business, signing, balance/withdrawal and scanner flags stay
unchanged. `xrpNativeBalanceObservation` on XRP distinguishes disabled,
misconfigured and configured local/public; every other chain reports
NOT_APPLICABLE. These are configuration flags only, not live proof.

## Actual acceptance boundaries

All regular test/CI checks use controlled synthetic loopback fixtures.
`XrpNativeObservationHttpTest` drives the actual authenticated HTTP route
and H2 backend, and the packaged-JAR MySQL acceptance tests the disabled
route/capability and dedicated reader restriction. No address, deposit
or withdrawal row is created by observation.

The sole opt-in public fixture is a keyless address, derived from the
first 20 SHA-256 bytes of the UTF-8 label
`java-wallet XRPL Testnet native balance public keyless fixture 2026-12-24`:
`c8463171dd4825cb1de51ac9e0cda1e0caf05318`. Its independently encoded
classic account is `rKExN7L9Qi5bu5eebADnpepFMpxCYAD9gC`. No private
key was generated. The optional `verifyXrpPublicObservation` task uses
the actual wallet route and only accepts typed missing account, exact
validated reference, null amounts and unchanged wallet tables for this
address. It is never run by ordinary tests/CI.

At 02:51:33 UTC on December 24, 2026, a single explicit public
attempt through the actual authenticated wallet HTTP route using the
fixed Ripple Testnet endpoint, ordinary environment HTTPS proxy and
existing trusted system Java CA store returned API code **515**.
The optional fixture exited with failure. No public account status,
balance or validated hash/height was established for this new candidate;
the provider/transport cause is not independently established. No
retries, alternate endpoints, certificate bypasses or weakened parser
were used. Earlier RC27 direct RPC evidence remains historical, not
new proof of this integrated route.

Local acceptance first exercised all 257 JUnit tests, with 256
passing and one fixture-only failure: AssertJ's primitive overload
caused Kotlin to unbox an expected-null Java Long tag before any
actual HTTP calls in that test. The application and packaged JAR
were unchanged; only that test assertion was corrected to a direct
null comparison. The focused rerun completed 9/9 actual XRP HTTP
tests and 8/8 existing WebApi tests, including actual tagless T
resolution, and the real Chromium authenticated wallet/H2 management
path passed. The unmodified built JAR has SHA-256
`34c1960cf2ac11800004e6e1ac793e4f13b63bcee9caa60dcb39971128bd9631`.
All 195 runtime dependencies matched the prior RC30 package exactly,
including core JAR SHA-256
`d3349e469256549b8acf0cc591df58266b28e271a046a42b84901f575d83f2da`.
No stable release, production activation or public-wallet network
acceptance is implied.
