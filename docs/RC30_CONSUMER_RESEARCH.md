# TokenCore RC30 developer consumer acceptance

Historical RC30 evidence. For later development dependency scope, see the
[RC31 consumer research](RC31_CONSUMER_RESEARCH.md). The original RC30 tests,
source and package digests below remain tied to RC30.

The RC30 adaptation was based on the exact [RC28 joint wallet consumer](https://github.com/RunlaiDeng/java-wallet/commit/5591f2a93076cb8b9357612ece84d18786966242),
which passed 243 standard and 40 real MySQL tests, but whose upstream
password-rotation and record-identity defects prohibit deployment. The
RC26 default branch remained unchanged during isolated research, as did
all historical RC27/RC28 candidate branches.

On December 24, 2026, the independently verified RC30 source
[wallet e6b5a95](https://github.com/RunlaiDeng/java-wallet/commit/e6b5a9528478d557cc73e60eda13911f8a5b09a3)
was fast-forwarded to the default development branch `master`.
The upstream
[Core 5f7dd4b](https://github.com/RunlaiDeng/tokencore/commit/5f7dd4b948099fdd711882257c165832767ef0fe)
was likewise selected for its default development branch. The exact
unpublished RC30 input below did not change. This is source promotion
only, not stable 3.0, production acceptance or deployment. Both research
observation routes and existing custody/withdrawal switches remain off
by default. No release, funds, signer deployment, or new enabled chain is
authorized by this source promotion.

The [isolated candidate CI](https://github.com/RunlaiDeng/java-wallet/actions/runs/51485715059)
passed 248 standard and 40 real MySQL tests, all with zero failures or
skips; local actual Chromium and packaged-JAR checks also passed.
The separate [default-branch verification](https://github.com/RunlaiDeng/java-wallet/actions/runs/51487293141)
independently rebuilt the exact input and passed 248 standard and 40 real
MySQL tests on the promoted source, with zero failures or skips. Those
reports were downloaded and checked separately from the isolated run.

## Exact upstream input

The upstream RC30 source is
[5f7dd4b](https://github.com/RunlaiDeng/tokencore/tree/5f7dd4b948099fdd711882257c165832767ef0fe).
The [official CI](https://github.com/RunlaiDeng/tokencore/actions/runs/51483222041)
completed Java 21, Java 25 and local TVM jobs. The
[official artifact 17727150246](https://github.com/RunlaiDeng/tokencore/actions/runs/51483222041/artifacts/17727150246)
was independently downloaded, manifest and source commit verified, and
checked against the GitHub archive digest.

| Payload | SHA-256 |
| --- | --- |
| Outer official CI ZIP | `4f1fd24222172bdf0badcecb671cb7dd721853c9dfe825edd86270a85a2b888e` |
| Maven-layout ZIP | `c27cf55c4c1d74711b6decca9899f97563e11cfc534d311a0d455c722c2e9be7` |
| Core JAR | `d3349e469256549b8acf0cc591df58266b28e271a046a42b84901f575d83f2da` |
| Core POM | `68d9d88cb27ecf5664a2c8d5bc6f04381d98291180f57ab7cd1b088843c83ed5` |
| GPL corresponding source | `d4e9647a684b655b722e0383058cec68a8a7315d30203e2a1d14890fcec2e128` |

The unique Maven coordinate is `io.github.runlaideng:tokencore:3.0.0-rc.30`.
All four modules are separately pinned in
[gradle/tokencore-candidate.properties](../gradle/tokencore-candidate.properties);
only core is linked. See [GPL source and notices](../licenses/THIRD-PARTY.md).
The wallet CI independently rebuilds from that exact source and checks
the nested library. There is no unverified artifact or version substitution.

## Local HSM record compatibility

The backend still uses a single configured keystore password. It exposes
no password-rotation endpoint. Core RC30's selected-record rotation does
not automatically rotate the Java Wallet installation, identity, or all
wallet files. Do not deploy mixed-password files or treat a per-ID
rotation as a backend-wide password change. The keystore/HSM remains
disabled by default, and key export and withdrawals retain their existing
separate controls.

A local regression restored synthetic valid backups under different IDs
with identical chain/address. Before the backend fix, the existing
`get_wallet_by_address` silently selected one ID, and both private-key and
mnemonic `import_wallet` overwrote one original historical file. The red
tests use actual Core keystore serialization, actual
`ScanKeyStoreConfig.init()` and existing HSM controller methods; the
private and mnemonic cases independently compare all file hashes.

The candidate preserves both existing records and rejects the ambiguous
address-keyed operation with an explicit legacy business error. An
address-specific lookup requires exactly one matching record (or reports
not found); the response does not disclose either ambiguous ID. A
valid explicit record ID still works. If a represented chain contains
duplicated addresses, an import first resolves the existing-address
match using Core's read-only key/path lookup. Only an unambiguous
existing match can overwrite; if preflight cannot resolve the intended
address, only a new record is allowed. Unrelated new imports and unique
existing-record imports preserve the old behavior. Same-JVM HSM imports,
derivations, rescans, and address lookup are serialized; this is not
coordination of processes sharing a keystore directory. No automatic
deletion, deduplication, address normalization, or key export is added.

Synthetic local tests also check an explicit selected Core RC30 rotation
with two valid same-address records: wrong password leaves files
unchanged, only the selected ID receives new credentials, the sibling
file stays identical, and a rescan retains both IDs. A fixed testnet
EVM HSM request verifies the selected record under the new fixture
password; the old-password sibling rejects that configuration. This is
offline compatibility, not verification of real hardware, production
wallet data or mixed-password operational support.

## Other boundaries

The existing BTC/EOS/EVM and refusal tests, default-disabled Solana and
Osmosis test-only observation routes and legacy HTTP/DB/browser tests
are retained. No new public endpoint is contacted. Historical Osmosis
testnet zero-result evidence belongs to RC27; Solana public connectivity
remains unverified. The promoted developer source does not authorize any new
production balance, deposit, withdrawal, signing, scan, or mainnet operation.
