# TokenCore RC34 dependency acceptance

This pin starts from [Wallet master d59d73b](https://github.com/RunlaiDeng/java-wallet/commit/d59d73b57a8433b0948df548a01a025338d773c6).
Its [prior CI](https://github.com/RunlaiDeng/java-wallet/actions/runs/51943033576)
is a baseline, not evidence for this upgrade.

- Core source: [6ff0b44](https://github.com/RunlaiDeng/tokencore/commit/6ff0b4411c483a8e835e8ced010f9e5268f17b6c).
- [Official master build 51962627655](https://github.com/RunlaiDeng/tokencore/actions/runs/51962627655)
  and [candidate build 51962173053](https://github.com/RunlaiDeng/tokencore/actions/runs/51962173053)
  both passed.
- [Master artifact 17917971258](https://github.com/RunlaiDeng/tokencore/actions/runs/51962627655/artifacts/17917971258)
  has outer SHA-256 `1a4441cf578c93e7cb1b9bb1dacefd384cb04bfecb6f54c74c5b1bcea58173aa`.
  The [candidate archive](https://github.com/RunlaiDeng/tokencore/actions/runs/51962173053/artifacts/17918225307)
  has a different outer ZIP hash and identical bytes for all 24 member files.
  The embedded source commit and 23 payload entries match the checksums, and
  all eight nested module JAR/POM members equal their standalone counterparts.

| Payload | SHA-256 |
| --- | --- |
| Maven ZIP | `d28bb3446e985f9318d987283b9dbec88300366e6b1d353f49d3036190351d05` |
| Core JAR | `516cef0c4590d4f0c7d5e3f17a154a60ce29f89e67ff282cadcbd6fe055fd409` |
| Core POM | `44f474252a3ef787053cb7ba6286a3e641723c8e263c8e18f01d3e1ff919de10` |
| Corresponding source archive | `37bde486efdd2a9edb2974fdb279bd84662b0b477fe67254320fd6359ef225b1` |

The [exact pins](../gradle/tokencore-candidate.properties) cover all four
module JAR/POM pairs. The three optional module JAR hashes are unchanged
from RC33. Wallet still links only the core JAR; the existing build
independently reproduces and verifies the Maven package and nested Boot JAR.

The [upstream Bitcoin witness address codec](https://github.com/RunlaiDeng/tokencore/blob/6ff0b4411c483a8e835e8ced010f9e5268f17b6c/docs/bitcoin-witness-addresses.md)
is an opt-in, offline public-address API. Wallet does not route it to address
generation, payments or withdrawals. Production source, configuration,
database migrations and existing regression behavior are unchanged; package-name
assertions point to the newly pinned dependency. See the
[historical RC33 acceptance](RC33_CONSUMER_RESEARCH.md) for its unchanged scope.
This is not a release, deployment, or settlement result.
