# TokenCore RC28 isolated consumer research

Historical candidate only. RC28 must not be deployed: later upstream testing
found password-rotation and backup-record identity defects. The separate
[RC30 research adaptation](RC30_CONSUMER_RESEARCH.md) uses a new exact
upstream artifact and has its own acceptance process.

This was a separate consumer **research** candidate based on the verified
[joint RC27 Solana/Osmosis wallet candidate](https://github.com/RunlaiDeng/java-wallet/commit/c8b06b390b2eb347df5f7c20442e11ceff823abd).
The RC26 wallet master and every RC27 candidate branch stayed unchanged during
that isolated test. RC30 was later promoted to default development source. The
[RC27 official wallet tests](https://github.com/RunlaiDeng/java-wallet/actions/runs/51475388639)
passed 240 standard and 40 real MySQL tests; this document does not count
those results as RC28 evidence.

## Exact upstream input

The upstream isolated RC28 research source is
[06c7c1d](https://github.com/RunlaiDeng/tokencore/tree/06c7c1dac79ebba4e6744df30044bf32e8bddef1).
The [official CI](https://github.com/RunlaiDeng/tokencore/actions/runs/51475932704)
completed its Java 21, Java 25 and local TVM jobs. The
[official artifact 17723506228](https://github.com/RunlaiDeng/tokencore/actions/runs/51475932704/artifacts/17723506228)
was downloaded and checked against the manifest, source commit, and GitHub's
published archive SHA-256.

| Payload | SHA-256 |
| --- | --- |
| Outer CI ZIP | `408fb092ffe305778ee5cae12042694d0d91ef57687c4e79dce775bddc15c37c` |
| Maven-layout ZIP | `7ed8db407cd238f7077bee0dc49a3be2e7d7397adb6ddb4c605b83909fe17cbe` |
| Core JAR | `a46dad37cceb428b4b5b0c777a3235c5ee35f20f574bed95e27f4d80bde2b28a` |
| Core POM | `f7483885894078c97678d97123216084d01a8cda17e9785bfff33b4a14c80201` |
| GPL corresponding source tar.gz | `21fb2b19f2548aae6232ac28c245f5b3ce149eb58bb81f0df3da09a6d57f3d42` |

The unique Maven coordinate is `io.github.runlaideng:tokencore:3.0.0-rc.28`.
All four module JAR/POM pairs were independently pinned in the historical
[RC28 pin](https://github.com/RunlaiDeng/java-wallet/blob/5591f2a93076cb8b9357612ece84d18786966242/gradle/tokencore-candidate.properties).
Only core was linked. The official wallet workflow rebuilt the exact source
before testing and verified the nested library hash; no RC27 archive or cache
entry was overwritten. The historical GPL source and build information is recorded in
[the RC28 THIRD-PARTY notice](https://github.com/RunlaiDeng/java-wallet/blob/5591f2a93076cb8b9357612ece84d18786966242/licenses/THIRD-PARTY.md).

## Compatibility scope

RC28 changes legacy UTXO and EOS address/key validation and cryptographic
implementations under existing Core APIs, including the structured EOS K1
signer. Existing wallet implementation and configuration are not changed.
Revalidate the same legacy entrypoints with only public test vectors and
fabricated chain data. The added package tests use the existing local
HSM controller and encrypted synthetic stores; they compare the synthetic
Bitcoin request to the independently Libauth-verified upstream fixture,
and EOS output to a fixed independently generated WharfKit Antelope 4.0.2
structured request on a fabricated chain ID. Valid scalar endpoints and
invalid group-order, network and key-length boundaries are tested. The
existing package tests still cover EVM envelopes, BCH refusal, TRC-20
library ABI/protobuf compatibility and Solana SDK. None of these fixtures
run a real HSM, external signer, funded wallet or transaction broadcast.

Solana and Osmosis read-only observations remain independent and disabled
by default. Existing local HTTP/SDK tests and MySQL permission/default
gates are retained. No new chain, address creation, signing, scanning,
withdrawal, deposit or generic balance capability is activated. The
historical publicly verified Osmosis synthetic zero observation belongs
to the RC27 baseline; no new external network request is needed for RC28
compatibility and Solana public connectivity remains unverified.

This candidate is neither a stable Release nor a production deployment
and does not qualify as a complete multi-chain wallet acceptance.
