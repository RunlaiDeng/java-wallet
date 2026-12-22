# Modernization notes

Baseline: master `30f11be96dab6e61206c4072357ec13343433050`.

- Spring Boot [4.2.1](https://spring.io/blog/2026/12/17/spring-boot-4-2-1-available-now/), its Kotlin 2.4.21 and Jackson 3 baseline, JDK 21, and [Gradle 8.14.9](https://docs.gradle.org/8.14.9/release-notes.html). Version selection follows the Boot dependency-management BOM rather than independently bumping all Java libraries.
- [Springdoc 3](https://springdoc.org/) provides OpenAPI/Swagger for Spring Boot 4. Application JSON now uses Jackson 3. Jackson 2 may still be present transitively for the unchanged blockchain SDKs.
- Keystore, scheduler, withdrawals, automatic hot-address setup, and API key export are toggled separately. Test any existing reverse-proxy IP policy because the app no longer trusts a supplied `X-Real-IP` header.
- Startup does not provision privileged accounts, remote RPCs, webhook destinations, or import old transactions. If previously installed sample credentials or API keys from old revisions, rotate them, including any runner token recorded by the old GitLab deployment config: a new commit cannot retroactively remove sensitive data from existing clones or Git history.
- Existing service keeps established SDK / chain adapter versions so existing signing and address interfaces are not changed without chain-specific vectors. The documented build does **not** certify address ownership, custody controls, chain confirmation, webhook delivery semantics, replay safety, or exactly-once payment. Config tables alone do not prove that all of their settings are enforced by all legacy workflows.
- No live RPC, wallet credentials, tokens or funds are needed for tests. Before any funded use, verify each chain with vetted vectors and a local or testnet node, exercise crash recovery and concurrent debits, review authorization and key management, and obtain independent security review. A default local Compose boot only demonstrates development setup.

The public fee recommendation routes no longer rely on the hard-coded legacy Earn/ETH Gas Station endpoints. BTC uses the configured node's `estimatesmartfee` with 6/3/2-block targets, converted to integer sat/vB, and the Ethereum API returns the same rounded-up node `eth_gasPrice` in all three legacy fields because that RPC supplies a single quote. Without a usable quote, give the existing explicit gas/fee input or configure the optional operator-controlled Ethereum fallback. BTC forks must have a node with the relevant RPC support or supply a reviewed fee explicitly.

To verify a specific local tokencore candidate rather than its published jar, run `./gradlew -PtokencoreCheckout=/path/to/tokencore clean check bootJar` and inspect `dependencyInsight --dependency tokencore --configuration runtimeClasspath` with the same option. An ordinary build never substitutes the local checkout.

The legacy Java 8/CentOS docker installer and the old privileged GitLab runner config have been retired. Do not rerun them from old revisions. The GitLab and GitHub workflows verify builds; no workflow in this upgrade deploys a wallet.

External signer replies are mapped by named fields (signed bytes, transaction ID, witness ID). The old positional construction mixed these fields. The synthetic regression test does not contact a real signer.
