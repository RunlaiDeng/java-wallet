package com.wallet.test

import com.wallet.biz.outbound.research.Eip1559NativeIntentResearch as Research
import java.math.BigInteger
import java.time.Instant
import java.util.HexFormat
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.web3j.crypto.Hash
import org.web3j.rlp.RlpEncoder
import org.web3j.rlp.RlpList
import org.web3j.rlp.RlpString
import org.web3j.rlp.RlpType

class Eip1559NativeIntentResearchTest {
    private val now = Instant.parse("2030-01-01T00:00:10Z")
    private val one = BigInteger.ONE
    private val zero = BigInteger.ZERO
    private val uint64Max = one.shiftLeft(64).subtract(one)
    private val uint256Max = one.shiftLeft(256).subtract(one)
    private val fixtureDestination = "0x" + "11".repeat(20)
    private val intent = Research.Intent(11_155_111.toBigInteger(), one.shiftLeft(63).add(7.toBigInteger()),
        21_000.toBigInteger(), fixtureDestination, one.shiftLeft(80).add(3.toBigInteger()),
        2_000_000_000.toBigInteger(), 40_000_000_000L.toBigInteger())
    private val small = intent.copy(nonce = zero, principalWei = one, maxPriorityFeePerGasWei = zero,
        maxFeePerGasWei = one)
    private fun sampleQuote(i: Research.Intent = intent, base: BigInteger = 30_000_000_000L.toBigInteger()) =
        Research.Quote(i.chainId, base, i.maxPriorityFeePerGasWei, i.maxFeePerGasWei,
            now.minusSeconds(10), now.plusSeconds(10))
    private val total = BigInteger("1208925820454629174706179")
    private val hex = HexFormat.of()

    // Independently produced by standard RLP byte serialization in Python
    // and OpenSSL KECCAK-256. All values and r/s scalars are public synthetic
    // constants, not derived from any key, account or signing operation.
    private val longVector = "0x02f88183aa36a788800000000000000784773594008509502f900082520894" +
        "11".repeat(20) + "8b010000000000000000000380c001a0" +
        "22".repeat(32) + "a0" + "33".repeat(32)
    private val longHash = "0x58fca20f2187da3405f2a1248901e64bb6aa565f125b5eab2b576836928502db"
    private val shortVector = "0x02e583aa36a780800182520894" + "11".repeat(20) + "0180c0800102"
    private val shortHash = "0x5267a51d6bb2e7e5f8f1624f0ab7fcbfe4fd2c67bf41c1633a58dd8052fa238e"

    @Test
    fun `independent large vector binds all twelve typed fields and exact original Keccak digest`() {
        val result = Research.inspectSignedShapeNotAuthorization(longVector, longHash, intent, sampleQuote(), total, now)
        assertThat(result.fixtureHash).isEqualTo(longHash)
        assertThat(result.cost.principalWei).isEqualTo(intent.principalWei)
        assertThat(result.cost.maximumFeeWei).isEqualTo(BigInteger("840000000000000"))
        assertThat(result.cost.maximumTotalWei).isEqualTo(total)
        assertThat(result.identityOrAuthorizationVerified).isFalse()
        assertThat(intent.nonce).isGreaterThan(Long.MAX_VALUE.toBigInteger())
        assertThat(encode(fields())).isEqualTo(longVector)
    }

    @Test
    fun `short list accepts canonical zero nonce and priority parity without asserting signature authorization`() {
        val result = Research.inspectSignedShapeNotAuthorization(shortVector, shortHash, small, sampleQuote(small, one),
            21_001.toBigInteger(), now)
        assertThat(result.cost.maximumFeeWei).isEqualTo(21_000.toBigInteger())
        assertThat(result.cost.maximumTotalWei).isEqualTo(21_001.toBigInteger())
        assertThat(result.fixtureHash).isEqualTo(shortHash)
        assertThat(result.identityOrAuthorizationVerified).isFalse()
    }

    @Test
    fun `maximum cost is principal plus gasLimit times cap not priority or quote sample base`() {
        assertThat(cost()).isEqualTo(Research.MaximumCost(intent.principalWei,
            BigInteger("840000000000000"), total))
        val clippedPriority = intent.copy(maxPriorityFeePerGasWei = intent.maxFeePerGasWei)
        // As in EIP-1559, sampled base+priority may exceed the cap; the max bound is unchanged.
        assertThat(cost(clippedPriority, sampleQuote(clippedPriority))).isEqualTo(cost())
        assertThrows<IllegalArgumentException> { cost(available = total.subtract(one)) }
        assertThrows<IllegalArgumentException> { cost(available = null) }
        assertThrows<IllegalArgumentException> { cost(available = uint256Max.add(one)) }
        assertThrows<IllegalArgumentException> { cost(available = one.negate()) }
        val overflow = small.copy(principalWei = uint256Max)
        assertThrows<IllegalArgumentException> { cost(overflow, sampleQuote(overflow, one), uint256Max) }
    }

    @Test
    fun `strict network nonce principal recipient gas and cap bounds fail closed`() {
        val wrong = listOf(
            intent.copy(chainId = one), intent.copy(chainId = sepoliaAlt),
            intent.copy(nonce = one.negate()), intent.copy(nonce = uint64Max),
            intent.copy(gasLimit = intent.gasLimit.subtract(one)), intent.copy(gasLimit = uint64Max.add(one)),
            intent.copy(destination = "0x" + "0".repeat(40)), intent.copy(destination = "0x" + "1".repeat(39)),
            intent.copy(destination = "0x" + "G".repeat(40)),
            intent.copy(principalWei = zero), intent.copy(principalWei = uint256Max.add(one)),
            intent.copy(maxPriorityFeePerGasWei = one.negate()),
            intent.copy(maxPriorityFeePerGasWei = intent.maxFeePerGasWei.add(one)),
            intent.copy(maxFeePerGasWei = zero), intent.copy(maxFeePerGasWei = uint256Max.add(one))
        )
        wrong.forEach { i -> assertThrows<IllegalArgumentException> { cost(i, sampleQuote(i), uint256Max) } }
        val lastNonce = intent.copy(nonce = uint64Max.subtract(one))
        assertThat(cost(lastNonce, sampleQuote(lastNonce))).isEqualTo(cost())
    }

    @Test
    fun `missing or mismatched quotes cannot be treated as zero or trusted fee`() {
        val q = sampleQuote()
        val invalid = listOf(null, q.copy(chainId = null), q.copy(chainId = one),
            q.copy(baseFeePerGasWei = null), q.copy(baseFeePerGasWei = one.negate()),
            q.copy(baseFeePerGasWei = intent.maxFeePerGasWei.add(one)),
            q.copy(maxFeePerGasWei = null), q.copy(maxFeePerGasWei = intent.maxFeePerGasWei.add(one)),
            q.copy(maxPriorityFeePerGasWei = null), q.copy(maxPriorityFeePerGasWei = zero),
            q.copy(observedAt = null), q.copy(expiresAt = null))
        invalid.forEach { assertThrows<IllegalArgumentException> { cost(quote = it) } }
    }

    @Test
    fun `quote time interval is bounded and freshness rechecked at inspection`() {
        val q = sampleQuote()
        val invalid = listOf(
            q.copy(observedAt = now.plusSeconds(1)), q.copy(expiresAt = now),
            q.copy(expiresAt = now.minusSeconds(1)), q.copy(observedAt = now.minusSeconds(31), expiresAt = now.plusSeconds(1)),
            q.copy(expiresAt = q.observedAt), q.copy(expiresAt = now.plusSeconds(21))
        )
        invalid.forEach { assertThrows<IllegalArgumentException> { cost(quote = it) } }
        val exactly30 = q.copy(observedAt = now, expiresAt = now.plusSeconds(30))
        assertThat(cost(quote = exactly30)).isEqualTo(cost())
        assertThrows<IllegalArgumentException> {
            Research.inspectSignedShapeNotAuthorization(longVector, longHash, intent, q, total, q.expiresAt!!)
        }
    }

    @Test
    fun `recomputed fixture digest cannot hide any changed header destination or value`() {
        val alternatives = listOf(
            RlpString.create(one), RlpString.create(intent.nonce.add(one)),
            RlpString.create(intent.maxPriorityFeePerGasWei.add(one)),
            RlpString.create(intent.maxFeePerGasWei.add(one)),
            RlpString.create(intent.gasLimit.add(one)),
            RlpString.create(hex.parseHex("55".repeat(20))),
            RlpString.create(intent.principalWei.add(one))
        )
        alternatives.forEachIndexed { index, field ->
            val mutated = fields().toMutableList().also { it[index] = field }
            rejectWire(encode(mutated))
        }
    }

    @Test
    fun `nonempty calldata or access lists and contract creation are rejected even with recomputed digest`() {
        val mutations = listOf(
            5 to RlpString.create(byteArrayOf()),
            7 to RlpString.create(byteArrayOf(1)),
            8 to RlpList(listOf(RlpList(listOf(RlpString.create(hex.parseHex("11".repeat(20))),
                RlpList(emptyList<RlpType>()))))),
            8 to RlpString.create(byteArrayOf())
        )
        mutations.forEach { (index, field) ->
            rejectWire(encode(fields().toMutableList().also { it[index] = field }))
        }
    }

    @Test
    fun `ECDSA shape bounds are strict but not authentication`() {
        val order = BigInteger("fffffffffffffffffffffffffffffffebaaedce6af48a03bbfd25e8cd0364141", 16)
        val mutations = listOf(
            9 to RlpString.create(BigInteger.TWO),
            10 to RlpString.create(zero),
            10 to RlpString.create(order),
            11 to RlpString.create(zero),
            11 to RlpString.create(order.shiftRight(1).add(one))
        )
        mutations.forEach { (index, field) ->
            rejectWire(encode(fields().toMutableList().also { it[index] = field }))
        }
        // Another well-formed dummy scalar changes the hash, but is still not proof of ownership.
        val alternate = encode(fields().toMutableList().also { it[10] = RlpString.create(one) })
        val altResult = Research.inspectSignedShapeNotAuthorization(alternate, digest(alternate), intent, sampleQuote(), total, now)
        assertThat(altResult.fixtureHash).isNotEqualTo(longHash)
        assertThat(altResult.identityOrAuthorizationVerified).isFalse()
    }

    @Test
    fun `list arity type framing and entire input are mandatory`() {
        val malformed = listOf(
            longVector.replaceRange(2,4,"01"), longVector.dropLast(2),
            longVector + "00", encode(fields().dropLast(1)), encode(fields() + RlpString.create(one)),
            "0x" + "00".repeat(385)
        )
        malformed.forEach { rejectWire(it) }
        assertThrows<IllegalArgumentException> {
            Research.inspectSignedShapeNotAuthorization(null, longHash, intent, sampleQuote(), total, now)
        }
        assertThrows<IllegalArgumentException> {
            Research.inspectSignedShapeNotAuthorization("0xzz", longHash, intent, sampleQuote(), total, now)
        }
    }

    @Test
    fun `canonical RLP integers strings and list lengths cannot be bypassed by equivalent values`() {
        val bytes = hex.parseHex(shortVector.substring(2))
        val nonMinimalString = text(byteArrayOf(2, 0xe6.toByte()) +
            bytes.copyOfRange(2,bytes.size-2) + byteArrayOf(0x81.toByte(),1,2))
        val longFormForShort = text(byteArrayOf(2,0xf8.toByte(),37) + bytes.copyOfRange(2,bytes.size))
        val leadingZeroLength = text(byteArrayOf(2,0xf9.toByte(),0,37) + bytes.copyOfRange(2,bytes.size))
        val smallFields = listOf<RlpType>(
            RlpString.create(small.chainId), RlpString.create(zero), RlpString.create(zero),
            RlpString.create(one), RlpString.create(small.gasLimit), RlpString.create(hex.parseHex("11".repeat(20))),
            RlpString.create(one), RlpString.create(byteArrayOf()), RlpList(emptyList<RlpType>()),
            RlpString.create(zero), RlpString.create(one), RlpString.create(BigInteger.TWO)
        )
        val zeroAsByte = encode(smallFields.toMutableList().also { it[1] = RlpString.create(byteArrayOf(0)) })
        val leadingZero = encode(smallFields.toMutableList().also { it[10] = RlpString.create(byteArrayOf(0,1)) })
        for (malformed in listOf(nonMinimalString,longFormForShort,leadingZeroLength,zeroAsByte,leadingZero)) {
            assertThrows<IllegalArgumentException> {
                Research.inspectSignedShapeNotAuthorization(malformed, digest(malformed), small,
                    sampleQuote(small, one), 21_001.toBigInteger(), now)
            }
        }
    }

    @Test
    fun `fixture must match independent exact hash and rejection leaks no supplied bytes`() {
        for (expected in listOf(null,"0x" + "00".repeat(32),"bad")) {
            val e = assertThrows<IllegalArgumentException> {
                Research.inspectSignedShapeNotAuthorization(longVector, expected, intent, sampleQuote(), total, now)
            }
            assertThat(e.message).doesNotContain(longVector, fixtureDestination)
        }
    }

    private val sepoliaAlt = BigInteger("11155112")
    private fun cost(i: Research.Intent = intent, quote: Research.Quote? = sampleQuote(),
                     available: BigInteger? = total) = Research.checkSyntheticMaximumCost(i,quote,available,now)
    private fun text(bytes: ByteArray) = "0x" + hex.formatHex(bytes)
    private fun digest(raw: String) = text(Hash.sha3(hex.parseHex(raw.substring(2))))
    private fun encode(list: List<RlpType>) = text(byteArrayOf(2) + RlpEncoder.encode(RlpList(list)))
    private fun fields(): List<RlpType> = listOf(
        RlpString.create(intent.chainId), RlpString.create(intent.nonce),
        RlpString.create(intent.maxPriorityFeePerGasWei), RlpString.create(intent.maxFeePerGasWei),
        RlpString.create(intent.gasLimit), RlpString.create(hex.parseHex(fixtureDestination.substring(2))),
        RlpString.create(intent.principalWei), RlpString.create(byteArrayOf()), RlpList(emptyList<RlpType>()),
        RlpString.create(one), RlpString.create(BigInteger("22".repeat(32),16)),
        RlpString.create(BigInteger("33".repeat(32),16))
    )
    private fun rejectWire(raw: String) {
        assertThrows<IllegalArgumentException> {
            Research.inspectSignedShapeNotAuthorization(raw,digest(raw),intent,sampleQuote(),total,now)
        }
    }
}
