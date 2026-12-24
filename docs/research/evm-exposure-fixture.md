# Legacy EVM monetary exposure: disposable CI research only

There is no runtime setting, Spring configuration, public API, production migration or
new payment capability in this research. The explicit internal fixture constructor
requires GitHub Actions run identity, the disposable per-run loopback MySQL test
database and exact test fixture credentials, or a specially named temporary H2 file.
The ordinary coordinator and gateway reject this reserved test-database identity
when used without the fixture permit or with nondurable mode. No actual network
credentials, private keys, HSM, raw transactions, Crypto assets or broadcasts are used.

The actual five legacy service functions share a research branch of the existing
gateway, which only uses a checked 127.0.0.1 HTTP fixture with proxy and redirects
disabled, has no external fee fallback, and terminates before any real signer or node
write. Even an already acknowledged *synthetic* reference cannot return as a
successful real service result. Direct tests of the actual coordinator simulate
an ACK or unknown result using explicit fixed placeholder effects, not signing or
submitting a transaction. The separate database schema in
`db/research/evm-exposure-fixture.sql` is not a production migration.

## Exact lab contract

- Use only the Sepolia chain identifier 11155111 and an immutable intent/lane/nonce.
  Only native value transfers with empty data or the exact canonical ERC-20
  transfer ABI are represented; zero token/native principal, arbitrary calldata and
  sums outside uint256 are refused. A destination address is not a code/delegation
  or gas-estimate proof.
- The real five paths provide their pending sender balance readings under the
  already-persisted lane. ETH withdrawal, native collection and fee funding keep
  exact native principal + gas price × gas limit. ERC-20 withdrawal and collection
  hold the exact token principal separately from native maximum fee. This is a lab
  check against the sampled node values, not a trusted finalized balance anchor.
- In an ordinary database transaction, lock the same intent and lane, compare
  the fingerprint, nonce and resource, check the synthetic balance again, insert
  one immutable 256-bit exposure row and move RESERVED to SIGNING. Any failed
  transaction cannot proceed to a fixture signer effect. The persisted row includes
  network/account/nonce, original request fingerprint, actual destination, exact gas
  price and limit, calldata digest, native principal/maximum fee, and optional
  token contract, recipient and atomic principal. The independent synthetic
  validated reference is recorded atomically with SIGNED and bound to that hold.
- The original daily policy still counts native withdrawal principal only.
  A uniquely indexed network/account may have just one unresolved research
  exposure. Known acknowledgment updates the nonce floor but deliberately retains
  both lane and monetary hold. There is no delete/release/expiration interface,
  the fixture tests reject different keys and modes across assets, and there is no
  "ACK means paid" rule. Unknown result, signing stop, restart and reorg retain the hold.
- Pre-sign cancellation remains available only when no signing claim/hold exists,
  for the exact original intent. Once the exposure has been claimed, not even a
  synthetic successful acknowledgment or reorg can release it.

## Isolation and history

Origin marks are inserted in the same transaction as the new fixture intent.
An already present historical intent without that mark, a phase/exposure mismatch,
an unmatched lane, mismatched fingerprint/reference or an unexplained historical
nonce floor causes the fixture to refuse use. This prevents migration of an
unknown monetary history by inference. Missing tables also refuse the fixture.
An H2 standard test and real disposable MySQL test use the actual ledger, not
a mock database; an independent runner JVM is stopped after a synthetic signing
claim and additional attempts are inspected after restart.

The fixture permit is not an application configuration option. This separation
does not claim to constrain a different executable, old binary, signer permission,
direct HSM operation, independent external writer, or a different database with
the same real account; there are no real accounts authorized for this fixture.
Before any future production design, prove all writers, databases and HSM access
are mutually isolated and uniformly enforce one shared mode. Do not install
these tables in an ordinary database or attempt to convert old histories.

To allow more than one payment safely or to ever release any monetary hold,
design and independently test a credible final block and balance anchor for the
same verified chain and account, matching exact transaction and receipt/fee
and token results, with controlled legacy/typed lanes, historical reconciliation,
rollback/reorg handling, and real HSM identity checks. Neither a pending balance,
transaction hash, node ACK, observed depth, failed execution nor this fixture
fulfills those gates. Relevant references:
[EIP-1898](https://eips.ethereum.org/EIPS/eip-1898),
[EIP-20](https://eips.ethereum.org/EIPS/eip-20),
[Ethereum execution receipt schema](https://github.com/ethereum/execution-apis/blob/main/src/schemas/receipt.yaml).
