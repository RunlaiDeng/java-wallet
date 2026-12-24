# Offline native ETH EIP-1559 research (not enabled)

Scope: a small internal, non-production component with no Spring registration,
HTTP/RPC entry point, configuration switch, key lookup, signer, broadcast,
database changes or changes to legacy routes. This is lab-only preparation
and wire-shape evidence. The currently integrated ETH withdrawal and receipt
implementations remain the legacy type-0 path. There is no new payment,
real fee quote, chain observation, signer integration or mainnet support.

## Local contract

- Only chain ID 11155111 is accepted (the Sepolia test network identifier);
  an input number is not independent network or genesis attestation.
- Positive native principal, gas limit at least 21,000 and at most
  2^64-1, transaction nonce below 2^64-1, nonzero canonical 20-byte
  destination, and uint256 wei caps are checked exactly using BigInteger.
  Zero priority is allowed; cap must be positive and priority <= cap.
  No calldata, access list, contract creation, token transfers or
  other transaction types are accepted.
- A caller-supplied synthetic quote must match the intended chain and both fee
  caps; the sampled base fee must be nonnegative and not exceed max fee.
  A complete observation and expiration interval is required; it must not
  be in the future or at/after expiry, and cannot exceed 30 seconds. This
  is a local research freshness policy, not an Ethereum consensus rule,
  trusted wall clock, or proof that a future block has that base fee.
- The maximum total equals exact principal plus gasLimit × maxFeePerGas;
  it must fit uint256 and be covered by the supplied synthetic balance,
  with no truncation. No balance, nonce or amount is reserved or spent.
  The actual effective fee may be lower. A 20-byte recipient with empty
  data does not prove an EOA, absence of delegation/code, successful execution,
  or gas sufficiency. Gas limits are not estimated in this lab.
- The inspection routine is explicitly named
  `inspectSignedShapeNotAuthorization`. It accepts the complete original
  0x02 envelope with precisely twelve canonical RLP fields, empty data and
  empty access list, compares every nonsignature field with the intent,
  checks structural parity and scalar bounds including low-s, and computes
  Keccak-256 over the original unmodified bytes. It requires a matching
  independent fixture hash; no leading-zero integers, nonminimal framing,
  unknown fields, nested unexpected lists, or trailing bytes are ignored.
  Its result never asserts identity, ownership, signature authenticity or
  authorization and does not output the raw envelope. It does not recover
  or verify an ECDSA sender; structural acceptance is **not** a valid signer
  result, send receipt or spend authority.

## Independent synthetic vectors

The acceptance vectors in `Eip1559NativeIntentResearchTest` were produced
offline from public integer constants without keys or signing using an
independent elementary Python RLP encoder (type-2 prefix plus list encoding)
and OpenSSL KECCAK-256 on the original byte sequence. Their supplied r/s
values are deliberately arbitrary structural fixtures, not signatures issued
by any user, HSM or wallet. No public account information or public testnet
requests were made. The tests also use the pinned Web3j RLP encoder for
field mutations, rehashing them so a semantic mismatch cannot pass by relying
only on the digest check.

| Fixture | Bytes | Exact maximum fee (wei) | Exact principal + fee (wei) | Required Keccak-256 |
|---|---:|---:|---:|---|
| Large nonce/amount | 132 | 840000000000000 | 1208925820454629174706179 | `58fca20f2187da3405f2a1248901e64bb6aa565f125b5eab2b576836928502db` |
| Zero nonce/priority/parity | 39 | 21000 | 21001 | `5267a51d6bb2e7e5f8f1624f0ab7fcbfe4fd2c67bf41c1633a58dd8052fa238e` |

A small independent reproduction script is in
[`eip1559-native-shape-fixtures.py`](eip1559-native-shape-fixtures.py).
It is an offline byte fixture generator, not a signer. It performs no network
access or transaction submission. No actual sender proof is asserted.

## Future integration gates (not implemented)

1. Establish a separately authenticated and tightly scoped test-network
   gateway with trusted configured endpoints, chain and genesis identity,
   robust fee/base-fee and pending nonce provenance, fresh block anchors,
   bounded timeouts, and validated gas estimation and delegation/code state.
2. Reserve exact principal **and** maximum fee durably against an authoritative
   balance before invoking an external signing service; bind network/account/
   nonce, fee caps, gas, destination, terms, quote anchor and idempotent intent.
   Coordinate shared sender lanes across legacy and typed modes, concurrent
   workers, restart and ambiguous outcomes. Preserve policy and review limits
   without silent fallback to legacy gas price or unchecked retries.
3. Independently validate the external HSM signer contract and actual ECDSA
   sender recovery/authorization against the expected account and exact
   type-2 signing preimage. Explicitly verify signature authenticity,
   canonical raw bytes and hash before any send; the shape research here
   intentionally cannot satisfy that gate.
4. Separately validate typed submission and receipt/reorg handling, including
   actual effective gas price, actual execution and settlement status, fee
   reconciliation/release, repeated and replacement attempts, and external
   receipt anchor and reorganization. Existing type-0 durable/receipt
   implementation and its tests are not proof of this type-2 path.
5. Require independently authorized non-production end-to-end evidence and
   review before enabling any production mode. No network, durable lane,
   HSM, user funds, production signer, true testnet or broadcast was exercised
   by these research fixtures.

Protocol references: [EIP-1559](https://eips.ethereum.org/EIPS/eip-1559),
[EIP-2718](https://eips.ethereum.org/EIPS/eip-2718),
[EIP-2681](https://eips.ethereum.org/EIPS/eip-2681),
[EIP-2](https://eips.ethereum.org/EIPS/eip-2),
[RLP](https://ethereum.org/en/developers/docs/data-structures-and-encoding/rlp/),
[Sepolia configuration](https://github.com/eth-clients/sepolia).
