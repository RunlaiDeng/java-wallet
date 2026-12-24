# BCH and future TokenCore 3.0 integration

## Verified scope

This is a source compatibility and acceptance checklist, **not** an
implementation of the new signer. The default Wallet development source uses
the checksum-pinned, unpublished TokenCore 3.0.0-rc.30 artifact in
[gradle/tokencore-candidate.properties](../gradle/tokencore-candidate.properties).
TokenCore
[329883f](https://github.com/RunlaiDeng/tokencore/commit/329883fa9a749e648476afc8d6e8c765874d217f)
adds an independently VM-tested native BCH offline payment and network-specific
CashAddress implementation. Its six legacy Bitcoin signing entry points
intentionally reject BCH; the new component does not perform node discovery,
broadcast, custody, chain confirmation, fee selection or HD/token spending.
The guard introduced in RC27 remains in the RC30 dependency, but the dedicated typed BCH
backend adapter has **not** been integrated into Java Wallet. The former
BCH/BSV node-signing paths are now fail-closed; their input to a remote
signing RPC included a private key. No evidence of actual disclosure has
been established. No new payment, signer, scheduler, or withdrawal is
enabled by this change.

## Current backend versus future SDK

| Backend source | Current behavior | Required migration boundary |
| --- | --- | --- |
| [WalletXServiceImpl.send](../src/main/kotlin/com/wallet/biz/xservice/impl/WalletXServiceImpl.kt) and [LegacyForkOutboundSafety](../src/main/kotlin/com/wallet/biz/outbound/LegacyForkOutboundSafety.kt) | BCH and BSV native withdrawals now return policy error 521 before wallet lookup, key access, node calls or transaction records, even with global and per-chain switches enabled. The previous remote-key-signing implementation has been removed. | Keep fork implementations separate. A future dedicated BCH adapter must explicitly reject token requests and unsupported data, preserve authorization and exact native amount, and never fall back to BTC/BSV or node signing. |
| [CollectServiceImpl](../src/main/kotlin/com/wallet/biz/handler/service/impl/CollectServiceImpl.kt) / [DynamicTaskScheduler](../src/main/kotlin/com/wallet/api/scheduler/DynamicTaskScheduler.kt) | Legacy direct fork collection rejects immediately, including the generic Bitcoin-fork collection entry when BCH/BSV is selected; the scheduler was not executing these chains. Queued rows are retained. | Validate collection as a separate entry point, with BCH-specific fee policy, evidence and durable processing. A new signer does not activate a scheduler. |
| [LegacyForkPublicRpc](../src/main/java/com/wallet/biz/rpc/LegacyForkPublicRpc.java) | BCH/BSV RPC clients allow only the required public single-call scan, fee, UTXO and watch-only address-import contract. Node signing, import of secret material, broadcast, arbitrary methods and batch requests reject before serialization. | Introduce a dedicated, explicitly bounded safe adapter only after independent end-to-end acceptance; never transmit key material to a blockchain node. |
| [HsmXServiceImpl](../src/main/kotlin/com/wallet/hsm/xservice/impl/HsmXServiceImpl.kt#L64-L80), [Omni signers](../src/main/kotlin/com/wallet/hsm/xservice/impl/HsmXServiceImpl.kt#L116-L151), [ChainSigningService](../src/main/kotlin/com/wallet/biz/signing/ChainSigningService.kt#L37-L53) | Generic Bitcoin/Omni signing endpoints delegate to the legacy Bitcoin signer, optionally through an external signer. A BCH wallet mistakenly passed to these endpoints will be refused by the updated Core guard. | Require explicit chain and wallet-identity validation for legacy endpoints; honor the refusal and prevent inappropriate fallback. The old BCH route constant is not an implemented dedicated signer. |
| [WalletXServiceImpl.getUtxos](../src/main/kotlin/com/wallet/biz/xservice/impl/WalletXServiceImpl.kt#L763-L794), [ForkWithdrawalPlan](../src/main/kotlin/com/wallet/biz/utils/ForkWithdrawalPlan.kt) | Legacy list-unspent data has address, amount and script fields; it is not a complete native BCH eligibility or token-free evidence contract. Prior fee/change logic allows a 546-unit change minimum. | Require trusted node/network provenance, verified exact previous outputs and complete token-free evidence. Account for the typed API's compressed single-key P2PKH input profile, 100-input limit, and 600-sat application floor. Reject unclear evidence or incompatible inputs instead of broadening capability claims. |
| [Address creation](../src/main/kotlin/com/wallet/biz/xservice/impl/WalletXServiceImpl.kt#L282-L325), [legacy conversion](../src/main/java/com/github/kiulian/converter/AddressConverter.java), [wallet import](../src/main/kotlin/com/wallet/hsm/xservice/impl/HsmXServiceImpl.kt#L153-L233), [address matching](../src/main/kotlin/com/wallet/biz/xservice/impl/WalletXServiceImpl.kt#L1034-L1037) | Legacy addresses are converted at the creation boundary; wallet import still returns the underlying address and DB lookup uses exact strings. | Review existing wallet IDs, chain-specific scripts, CashAddress prefix/checksum and watch-only/deposit lookup compatibility. The new component accepts explicit prefixed native destinations, not ambiguous Base58 or prefixless strings. Do not silently change identities, private keys, or stored addresses. |

## Acceptance gates before using a new Core artifact

1. The exact packaged RC30 dependency was independently verified against
   existing wallet routes before its source-only promotion to master.
   A future artifact or signer integration must pass the same independent
   gates; a green Core component alone does not activate BCH operations.
2. Implement and verify a dedicated BCH-only backend separately from the
   existing BTC, BSV and Omni implementations. Confirm authorization,
   node/network and previous-output evidence, native-only input constraints,
   reviewed fee/change, and rejection of token/unsupported inputs. Fail
   closed when any prerequisite is absent. The new offline SDK alone is
   not backend custody, broadcasting or payment.
3. Validate durable intent/retry/reconciliation and canonical receipt and
   accounting behavior independently before proposing production use.
   Preserve the global and per-chain policy boundaries; do not introduce a
   new default-enabled BCH switch.
4. Cover the real wallet entry points with synthetic offline node/wallet
   fixtures and independently reviewed package vectors before any separate
   live network acceptance. Existing
   [ForkWithdrawalChangeTest](../src/test/kotlin/com/wallet/test/ForkWithdrawalChangeTest.kt)
   retains pure fee, input and change arithmetic tests without opening
   the withdrawn payment route. The new
   [ForkOutboundSafetyTest](../src/test/kotlin/com/wallet/test/ForkOutboundSafetyTest.kt)
   tests early service denial and the public-only node boundary using
   dummy values and loopback. Neither is signature, broadcast or settlement evidence.

## Read-only capability reporting

`GET /block_chain/v1/get_chain_capabilities` describes declared backend routes,
not usage authorization or payment results. For BITCOINCASH,
`bchNativePaymentAdapter = LEGACY_NODE_SIGNING_DISABLED_TYPED_ADAPTER_NOT_INTEGRATED`
distinguishes the removed unsafe route from the unintegrated typed SDK.
Other chains return `NOT_APPLICABLE` for that BCH-specific field.
Both BITCOINCASH and BITCOINSV now have `nativeWithdrawalRoute=false`
and `legacyForkOutboundSafety=LEGACY_NODE_SIGNING_BLOCKED`. Their
address-creation route, configured catalog symbols and public read paths
are unchanged. The BCH native scanner remains
`IMPLEMENTED_NOT_SCHEDULED`, watch-only import remains `LEGACY_RPC`, and
`liveVerification` remains `NOT_PERFORMED`. The global withdrawal switch is
not proof of BCH-specific operation. Core's `LOCAL_TESTED` BCH native/CashAddr
features refer to the offline Core component only.
