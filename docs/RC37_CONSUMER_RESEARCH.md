# TokenCore RC37 dependency acceptance

This pin starts from [Wallet master 26772af](https://github.com/RunlaiDeng/java-wallet/commit/26772af236de51f83646a9c78e0106330941460e).
The [RC36 baseline](https://github.com/RunlaiDeng/java-wallet/actions/runs/51986264429)
and [historical RC36 verification](RC36_CONSUMER_RESEARCH.md) remain separate evidence.

- Core source: [e41efe9](https://github.com/RunlaiDeng/tokencore/commit/e41efe9d3675cfe33ab8db953ee6091671f20452).
- [Official master build 51991366798](https://github.com/RunlaiDeng/tokencore/actions/runs/51991366798)
  and [candidate build 51990883607](https://github.com/RunlaiDeng/tokencore/actions/runs/51990883607)
  both passed.
- [Master artifact 17927659957](https://github.com/RunlaiDeng/tokencore/actions/runs/51991366798/artifacts/17927659957)
  has outer SHA-256 `bc1b49a3e153b18696606b9dd9b8fe5b3c2f22cc36700a0d0dbcaa3a77e30ec9`.
  [Candidate artifact 17928857976](https://github.com/RunlaiDeng/tokencore/actions/runs/51990883607/artifacts/17928857976)
  has outer SHA-256 `84774eb5eab97889bba5e62f1230d0465767dc79256d4270abd4b303b8b4f0a2`.
  All 24 file payloads are identical; all 23 manifest checksums and the source
  revision were verified. Each of the eight nested Maven JAR/POM members
  equals its standalone counterpart.

| Payload | SHA-256 |
| --- | --- |
| Maven ZIP | `6f60840ee7244743fc6c68d88c7e5449466a3df1a659eaf5b821aa1a006d91fa` |
| Core JAR | `9fc4b2c9acab70dc056a823be4a6b40c7319fb7b1b777d81204a22269b062436` |
| Core POM | `9444b0cb8c852a0bd092756126344fdb6c7320c3778fe08b023800610df8e0bb` |
| Corresponding source archive | `b21690c935b7e294c2e93693d90fe5e0f82a7c4d05260562edab21a94f1bd6a5` |

The [exact pin](../gradle/tokencore-candidate.properties) covers all four
module JAR/POM pairs. The three optional module JAR hashes are unchanged from
RC36. Wallet links only the core JAR; CI reproduces the upstream package and
checks the actual nested Boot JAR.

The [upstream TON public address format API](https://github.com/RunlaiDeng/tokencore/blob/e41efe9d3675cfe33ab8db953ee6091671f20452/docs/ton-public-address.md)
is opt-in and offline. Its support for basechain and masterchain address
formats does not change the optional TON wallet or open a Wallet service route. Production source, configuration, migrations and existing test
behavior stay unchanged; dependency labels point to the new artifact only.
This is not a release, deployment or settlement result.
