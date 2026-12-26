# TokenCore RC32 dependency acceptance

This Wallet adaptation starts from the existing [RC31 Wallet master](https://github.com/RunlaiDeng/java-wallet/commit/0cc5be0801fa1809c62996d1da627f68ddf2b164), whose [independent CI](https://github.com/RunlaiDeng/java-wallet/actions/runs/51905687865) passed 278 standard tests and 60 disposable MySQL tests. Those baseline counts do not attest the new Wallet build. The migration changes only dependency provenance/pins, consumer tests and documentation. The application sources, database migrations, route policy, and disabled defaults are unchanged.

## Exact upstream package

- Core commit [1c49ea7](https://github.com/RunlaiDeng/tokencore/commit/1c49ea7cb6e25d68043e5d14c8614bd998d55149).
- [Master CI 51910626568](https://github.com/RunlaiDeng/tokencore/actions/runs/51910626568) and [isolated candidate CI 51910144320](https://github.com/RunlaiDeng/tokencore/actions/runs/51910144320) both passed. Master reported 338/338 on each Java 21/25 matrix job; Java 8/11, independent consumers and local TVM passed.
- [Master artifact 17897339135](https://github.com/RunlaiDeng/tokencore/actions/runs/51910626568/artifacts/17897339135) and [isolated artifact 17896994360](https://github.com/RunlaiDeng/tokencore/actions/runs/51910144320/artifacts/17896994360): checked each outer digest, the source commit, complete manifest, and eight nested JAR/POM payloads. Their Maven ZIP, Core JAR, and corresponding source archive match byte for byte.

| Payload | SHA-256 |
| --- | --- |
| Outer master artifact | `c2b5216f21d4855f55e1cc5b7025567ac62f79748c8e7ad664248b55c50dd8e4` |
| Outer isolated artifact | `927a8e5e920cf43f60d454a783ecb19192ec52acdc07bffaa664787053971795` |
| Maven ZIP | `6fa384b4c71eb62f9b2de0464b6295db37ed0bed46db28063132470d743cb08d` |
| Core JAR | `7d1c6e28c879446602c6238fc4ab68ec00f48b40151425c0a384b98576dac961` |
| Core POM | `7e32958b87e0c8351319afb7cf921048490b0add61e3471055bbcdadb8eb7449` |
| Corresponding source archive | `8df8b4e8cd9a2e7f48eac74de4b37dc3150db29bd248ab8b30b4008e60457b5d` |

The [exact pins](../gradle/tokencore-candidate.properties) remain mandatory. Relative to RC31, the Core JAR has the same entries; only the three XRP payment or capability class files differ. Their public API change is additive. The three optional module JARs are byte-identical, and the four POMs differ only in version coordinates. Wallet still links only the core JAR. Candidate CI independently rebuilds upstream from pinned source; verifies the exact archive, four module JAR/POM pairs, and Boot JAR; and runs the standard, packaged/real MySQL and restart gates.

## XRP does not get a service route

The new [offline NetworkID factory](https://github.com/RunlaiDeng/tokencore/blob/1c49ea7cb6e25d68043e5d14c8614bd998d55149/docs/xrp-network-id.md) does not select a network, broadcast or confirm. The authenticated Wallet inventory test verifies that the SDK feature, an XRP catalog entry, and the enabled global withdrawal switch still do not enable XRP address, balance, transaction, withdrawal, scan, or watch-only routes. Existing Stellar, Solana, Osmosis, legacy withdrawal and HSM acceptance tests remain in place.

No opt-in route or service operation was added. This dependency acceptance does not release or deploy either project or establish live custody, signing, or settlement.
