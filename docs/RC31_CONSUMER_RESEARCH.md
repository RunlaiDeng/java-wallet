# TokenCore RC31 developer consumer acceptance

The Wallet RC31 adaptation is based on the exact RC30 development source
[b08ac08](https://github.com/RunlaiDeng/java-wallet/commit/b08ac08b4fd3b5d1a1fa7b1f1c18c2adc6e80cd4).
That baseline had 265 standard and 60 independently reported disposable
MySQL tests in [CI 51508063096](https://github.com/RunlaiDeng/java-wallet/actions/runs/51508063096);
those counts belong to RC30, not the RC31 consumer. This adapts the dependency
without merging the separate finalized-balance or monetary-reservation
experiments, and does not enable any new backend route.

## Exact upstream package

- Source commit: [d3c2b99982df927bfd11336d842e9db121ff6e03](https://github.com/RunlaiDeng/tokencore/tree/d3c2b99982df927bfd11336d842e9db121ff6e03)
- Upstream [candidate CI 51671498898](https://github.com/RunlaiDeng/tokencore/actions/runs/51671498898):
  Java 21 and Java 25 tests and local TVM job completed successfully.
- [Official isolated artifact 17803585756](https://github.com/RunlaiDeng/tokencore/actions/runs/51671498898/artifacts/17803585756):
  archive digest, source commit and all 23 manifest entries verified; all
  eight nested Maven JAR/POM payload hashes independently matched.
- The separate upstream [master CI 51672176694](https://github.com/RunlaiDeng/tokencore/actions/runs/51672176694) also completed successfully, with 334/334 tests for each Java 21 and 25 run.
  Its [master artifact 17803351411](https://github.com/RunlaiDeng/tokencore/actions/runs/51672176694/artifacts/17803351411) was checked independently: exact source, all 23 manifest entries, all eight nested JAR/POM hashes, and corresponding source archive matched. The two Maven ZIPs were byte-identical; the Wallet uses the master artifact provenance.

| Payload | SHA-256 |
| --- | --- |
| Outer isolated official CI ZIP | `2b925062320949675761f3fc27029b0707bd3baac59f4ff8aeb089dd411c45ab` |
| Outer master official CI ZIP | `72a8d93d9154b7665e3566fc4dcedd6feacfd5878f4971e48cca2439d7fc76f6` |
| Maven ZIP | `37b6c5a82c7bdf25ec820cb074851ebbc30ff62c180026f9330d5fb13da7821b` |
| Core JAR | `cb1b5ad23f720508b52864966aaa93e7f51cf8a0655cb2d9244f993fa57b4e05` |
| Core POM | `86221057811ec991291775d89bde20e3e9fd847f69236f3e365dd972ae397f8c` |
| Corresponding source | `15d106bd50b4e7155d1390dc0716744bbf11fa290f71e0355354414d3f61e286` |

The coordinate is `io.github.runlaideng:tokencore:3.0.0-rc.31`.
See [all exact module pins](../gradle/tokencore-candidate.properties) and
[corresponding source notices](../licenses/THIRD-PARTY.md). The verification
workflow selects the same image-provided Temurin runtime build
21.0.13.1+2 as the upstream artifact on Ubuntu 24.04 and refuses a
different runtime. The Maven archive and core JAR digests remain independent
hard gates. The Wallet workflow rebuilds the exact Core SHA, verifies its
ZIP, compiles with the locked JAR/POM and checks the nested boot JAR.
Observe the test reports from the exact Wallet commit; do not reuse RC30 counts.

## Stellar M-address interoperability

The test-only Wallet consumer calls the newly packaged Core API using three
public synthetic TESTNET vectors recorded by the official Stellar SDK in
[Core's independent vector fixture](https://github.com/RunlaiDeng/tokencore/blob/d3c2b99982df927bfd11336d842e9db121ff6e03/src/test/resources/stellar-muxed-payment-reference.json).
It compares the full XDR and hash for native recipient IDs zero and one
and a classic issued asset recipient carrying maximum uint64, with exact
long-sized amounts. G-address-only paths remain separate and fail on muxed
destination. The authenticated HTTP inventory test verifies that a Stellar
catalog symbol and global withdrawal switch cannot enable Stellar backend
address, balance, withdrawal, scan or watch-only routes.

This source pin does not integrate Stellar into the backend, turn the
library's offline support into custody or broadcasting, change production
settings or authorize a real transfer. The deliberately unfunded published
fixture accounts are for offline tests only. See [upstream limitations](https://github.com/RunlaiDeng/tokencore/blob/d3c2b99982df927bfd11336d842e9db121ff6e03/docs/stellar-muxed-recipients.md).
The existing local HSM, durable outbound, BCH/BSV refusal, nonproduction
native observations and packaging boundaries remain subject to their
independent deployment gates. No Release or deployment is created.
