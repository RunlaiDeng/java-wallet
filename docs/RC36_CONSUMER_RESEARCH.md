# TokenCore RC36 dependency acceptance

This pin starts from [Wallet master 9ace4c6](https://github.com/RunlaiDeng/java-wallet/commit/9ace4c6111d1cc951e18ee85be11fc372f877060).
The [RC35 baseline](https://github.com/RunlaiDeng/java-wallet/actions/runs/51978944162)
and [historical RC35 verification](RC35_CONSUMER_RESEARCH.md) remain separate evidence.

- Core source: [e631a21](https://github.com/RunlaiDeng/tokencore/commit/e631a21b1f56729955228293fac1662ff6a723eb).
- [Official master build 51984514315](https://github.com/RunlaiDeng/tokencore/actions/runs/51984514315)
  and [candidate build 51983843677](https://github.com/RunlaiDeng/tokencore/actions/runs/51983843677)
  both passed.
- [Master artifact 17926297360](https://github.com/RunlaiDeng/tokencore/actions/runs/51984514315/artifacts/17926297360)
  has outer SHA-256 `9b25a9d78e8090d9b1f7dfdaf5a1321d5fb608202d33a829018541e8fcbb2759`.
  [Candidate artifact 17925986849](https://github.com/RunlaiDeng/tokencore/actions/runs/51983843677/artifacts/17925986849)
  has outer SHA-256 `b2888bd3cf2a1577d2130183ea6d3581e5a13c1d95f909e9a31bfb05e72809d8`.
  All 24 file payloads are identical; all 23 manifest checksums and the source
  revision were verified. Each of the eight nested Maven JAR/POM members
  equals its standalone counterpart.

| Payload | SHA-256 |
| --- | --- |
| Maven ZIP | `17ff41a1de94ec841e2b14854ce2569e8f5e685f093e28087fff098c1eee0a23` |
| Core JAR | `e271e6a0869f5fa6a3c873d24165cb7124c75af523136807672c2ff090aa4c3a` |
| Core POM | `ea261b092bc6dbaa98e84841aeae17ed89c51393cbe599d0c07fc242589922ba` |
| Corresponding source archive | `6f50a1c1def812b8f1369b646f443723269ba966fdfa8bb6015cb6ca490675a1` |

The [exact pin](../gradle/tokencore-candidate.properties) covers all four
module JAR/POM pairs. The three optional module JAR hashes are unchanged from
RC35. Wallet links only the core JAR; CI reproduces the upstream package and
checks the actual nested Boot JAR.

The [upstream XDC public address format API](https://github.com/RunlaiDeng/tokencore/blob/e631a21b1f56729955228293fac1662ff6a723eb/docs/xdc-address-format.md)
is opt-in and offline. The `xdc` and `0x` spelling does not establish
network identity. Wallet does not enable an XDC route or change generic EVM
behavior. Production source, configuration, migrations and existing test
behavior stay unchanged; dependency labels point to the new artifact only.
This is not a release, deployment or settlement result.
