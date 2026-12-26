# TokenCore RC33 dependency acceptance

This Wallet adaptation starts from [Wallet master ffa5456](https://github.com/RunlaiDeng/java-wallet/commit/ffa5456c905a0f7144acaffe0b773cb4b7bd302c),
whose [independent CI](https://github.com/RunlaiDeng/java-wallet/actions/runs/51930528403) passed 283 standard tests and 60 disposable MySQL tests.
That prior run is a baseline, not evidence for this upgrade. Wallet production
sources, routes, migrations and disabled defaults are unchanged.

## Exact Core package

- Core [19f9a11](https://github.com/RunlaiDeng/tokencore/commit/19f9a11147079fee531ce52b6302fe8daf3d566f).
- [Master CI 51936018078](https://github.com/RunlaiDeng/tokencore/actions/runs/51936018078)
  and [candidate CI 51935444502](https://github.com/RunlaiDeng/tokencore/actions/runs/51935444502) both passed. The master report has
  342 tests each under Java 21 and 25, plus Java 8/11, independent package consumers and local TON TVM.
- [Master artifact 17906708998](https://github.com/RunlaiDeng/tokencore/actions/runs/51936018078/artifacts/17906708998)
  has outer SHA-256 `a5970acb943bb289b9f3e585cf82e2d487e13c939b96c7e9b62a14023ea680e6`.
  The [isolated artifact](https://github.com/RunlaiDeng/tokencore/actions/runs/51935444502/artifacts/17907925071)
  has a different outer digest but all 24 packed files are byte-identical.
  The source commit, 23-entry manifest, corresponding source and eight nested JAR/POM files were independently checked.

| Payload | SHA-256 |
| --- | --- |
| Maven ZIP | `4aeefdc8f972c987f7ba4a2b64ae140d63b1d6b934a2da1bf452d82c2017bfb8` |
| Core JAR | `f8a242daddbe6540745e7f361b66754caa220c726654bb5723558c72fdac519b` |
| Core POM | `e759e59107af100e82dd296f4d1559b2dd739e9535cd4c720a5d059498d6eccb` |
| Corresponding source archive | `b06bb74aabe57797d8f1d36cf2f9ffd44c39e2891455efcd822f3ad923d49ebb` |

The [exact pins](../gradle/tokencore-candidate.properties) include all four
JAR/POM pairs. The change from the RC32 Core adds the CreateAccount class
and expands the offline capability matrix; the three optional module JARs
are unchanged and the POMs differ only by version. Wallet still packages
only the core JAR of those modules. Its candidate workflow reproduces the
Core from pinned source, checks the Boot JAR and runs the standard, packaged
and real disposable MySQL gates.

## No Stellar account-creation service route

The new [Stellar account-creation signer](https://github.com/RunlaiDeng/tokencore/blob/19f9a11147079fee531ce52b6302fe8daf3d566f/docs/stellar-account-creation.md)
is offline. A Wallet-classpath test checks one official public fixture,
including an exact envelope and transaction hash and wrong-network rejection.
The authenticated capability-inventory test continues to reject implications
from a Stellar catalog entry even with the withdrawal toggle on. It
distinguishes offline Core support from absent Wallet address creation,
balance, transaction, fee, withdrawal, scan and watch-only routing. The
existing XRP, Stellar muxed-payment, Solana and Osmosis tests remain in
place. This is not a deployment, release, live account creation or settlement.
