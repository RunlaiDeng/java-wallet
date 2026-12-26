# TokenCore RC35 dependency acceptance

This pin starts from [Wallet master ae120cc](https://github.com/RunlaiDeng/java-wallet/commit/ae120ccc06d23d44f82a9ca1cd2332ac05258215).
The [RC34 baseline](https://github.com/RunlaiDeng/java-wallet/actions/runs/51964372387) and
[historical RC34 verification](RC34_CONSUMER_RESEARCH.md) remain separate evidence.

- Core source: [7a7d37b](https://github.com/RunlaiDeng/tokencore/commit/7a7d37bbf3f55f5839f2f5e979c1b4dddea16b9c).
- [Official master build 51977359132](https://github.com/RunlaiDeng/tokencore/actions/runs/51977359132)
  and [candidate build 51976654802](https://github.com/RunlaiDeng/tokencore/actions/runs/51976654802)
  both passed.
- [Master artifact 17923098190](https://github.com/RunlaiDeng/tokencore/actions/runs/51977359132/artifacts/17923098190)
  has outer SHA-256 `702ddeacbcb35f7f1c8ce2b61888b3fe0297f8c31e3aeda3e00497034f0ef8da`.
  The [candidate artifact 17923024521](https://github.com/RunlaiDeng/tokencore/actions/runs/51976654802/artifacts/17923024521)
  has a distinct outer ZIP hash and identical bytes for all 24 member files.
  The source commit and all 23 checksummed entries were verified, and all eight
  nested Maven JAR/POM members equal their standalone counterparts.

| Payload | SHA-256 |
| --- | --- |
| Maven ZIP | `43e8f4ed639497156c5b9ffb755a954ef77572f339c42f24da08b1be97eba67b` |
| Core JAR | `a4064e8ed57e85380cb73d2dfa41baeef8e9c754489fa73c96e8aa8182f329e7` |
| Core POM | `98b70068cd204897b4da2d9a9705e0427f78dec72fb6dc38e9ab83a6520f7d95` |
| Corresponding source archive | `f5588964981f812666399994ff005d8022c008bd8d6ba9910f77e3842381e4e1` |

The [exact pins](../gradle/tokencore-candidate.properties) cover all four module
JAR/POM pairs. The three optional module JAR hashes are unchanged from RC34.
Wallet still links only the core JAR; the existing CI independently reproduces
and verifies the upstream package and nested Boot JAR.

The [upstream SS58 AccountId32 codec](https://github.com/RunlaiDeng/tokencore/blob/7a7d37bbf3f55f5839f2f5e979c1b4dddea16b9c/docs/ss58-accountid32.md)
is an opt-in offline public-address API. It adds no Wallet address-generation,
read-only chain data, payment or withdrawal route. Production source,
configuration, migrations and existing test behavior are unchanged; only
dependency assertions refer to the new artifact. This is not a release,
deployment or settlement result.
