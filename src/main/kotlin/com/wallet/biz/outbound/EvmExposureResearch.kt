package com.wallet.biz.outbound

import com.wallet.biz.config.WalletProperties
import com.wallet.biz.domain.dict.ErrorCode
import com.wallet.biz.domain.exception.BizException
import com.zaxxer.hikari.HikariDataSource
import java.math.BigInteger
import java.nio.file.Path
import java.util.HexFormat
import javax.sql.DataSource
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.web3j.crypto.Hash

/** No Spring registration or application setting. This permit exists only for disposable CI fixture databases. */
internal class EvmExposureFixturePermit private constructor() {
    companion object {
        const val network = "eip155:11155111"
        private val h2File = Regex("jdbc:h2:file:.*[/\\\\]wallet-exposure-research(?:;.*)?")
        private val mysqlName = Regex("jdbc:mysql://[^/]+/wallet_outbound_exposure_[0-9]+(?:[?;].*)?")
        private fun url(source: DataSource): String? = when(source) {
            is DriverManagerDataSource -> source.url
            is HikariDataSource -> source.jdbcUrl
            else -> null
        }
        fun reservedFixtureDatabase(source: DataSource): Boolean {
            val value = url(source) ?: return false
            return mysqlName.matches(value) || h2File.matches(value)
        }

        /** No configuration/property path can construct this; verify the exact CI fixture URL and mode. */
        fun obtain(source: DriverManagerDataSource, props: WalletProperties): EvmExposureFixturePermit {
            val run = System.getenv("GITHUB_RUN_ID")
            check(System.getenv("GITHUB_ACTIONS") == "true" && run != null && run.matches(Regex("[0-9]+"))) {
                "Exposure fixture is restricted to the isolated CI runner"
            }
            check(props.operations.durableEvm && props.tokencore.ethereumChainId == "11155111") {
                "Exposure fixture requires durable Sepolia mode"
            }
            val value = source.url ?: error("Exposure fixture URL is missing")
            if (value.startsWith("jdbc:mysql:")) {
                check(value == "jdbc:mysql://127.0.0.1:13306/wallet_outbound_exposure_$run?sslMode=REQUIRED&connectTimeout=10000&socketTimeout=15000")
                check(source.username == "wallet" && source.password == System.getenv("WALLET_LEDGER_FIXTURE_PASSWORD") &&
                    source.password?.matches(Regex("[a-f0-9]{48}")) == true)
            } else {
                val prefix = "jdbc:h2:file:"
                val suffix = ";DB_CLOSE_DELAY=0;LOCK_TIMEOUT=10000"
                check(value.startsWith(prefix) && value.endsWith(suffix))
                val file = Path.of(value.removePrefix(prefix).removeSuffix(suffix)).toAbsolutePath().normalize()
                val root = Path.of(System.getProperty("java.io.tmpdir")).toRealPath()
                check(file.fileName.toString() == "wallet-exposure-research" &&
                    file.parent.toRealPath().startsWith(root) && file.parent.toRealPath() != root)
                check(source.username == "sa" && source.password.isNullOrEmpty())
            }
            return EvmExposureFixturePermit()
        }
    }
}

/** Snapshot of the actual existing pending reads, not a trusted final balance anchor. */
internal data class EvmPendingExposureBalance(val nativeWei: BigInteger, val tokenUnits: BigInteger? = null)

/** Legacy native or exact standard ERC20 transfer terms; no arbitrary calldata in this lab. */
@ConsistentCopyVisibility
internal data class EvmExposurePlan private constructor(
    val destination: String,
    val nativePrincipalWei: BigInteger,
    val gasPriceWei: BigInteger,
    val gasLimit: BigInteger,
    val maximumFeeWei: BigInteger,
    val calldata: String,
    val calldataHash: String,
    val tokenContract: String?,
    val tokenRecipient: String?,
    val tokenPrincipalUnits: BigInteger?
) {
    fun terms(walletCode: String) = listOf(walletCode, destination, nativePrincipalWei.toString(),
        gasPriceWei.toString(), gasLimit.toString(), calldata)

    fun verifyBalance(snapshot: EvmPendingExposureBalance) {
        val total = nativePrincipalWei.add(maximumFeeWei)
        valid(uint(total) && uint(snapshot.nativeWei), "Invalid exposure native balance or bound")
        if (snapshot.nativeWei < total) throw BizException(ErrorCode.INSUFFICIENT_BALANCE.code, "Exposure native balance is insufficient")
        if (tokenPrincipalUnits == null) {
            valid(snapshot.tokenUnits == null, "Unexpected native exposure token balance")
        } else {
            val balance = snapshot.tokenUnits ?: throw EvmOutboundFields.invalid("Missing exposure token balance")
            valid(uint(balance), "Invalid exposure token balance")
            if (balance < tokenPrincipalUnits) throw BizException(ErrorCode.INSUFFICIENT_BALANCE.code, "Exposure token balance is insufficient")
        }
    }

    companion object {
        private val transfer = Regex("0xa9059cbb0{24}[a-f0-9]{40}[a-f0-9]{64}")
        private val hex = HexFormat.of()
        fun fromTerms(destination: String, value: BigInteger, price: BigInteger, gas: BigInteger, payload: String): EvmExposurePlan {
            val dest = EvmOutboundFields.address(destination)
            val data = EvmOutboundFields.data(payload)
            valid(dest != "0x" + "0".repeat(40) && uint(value) && uint(price) && uint(gas) &&
                price.signum() > 0 && gas.signum() > 0 && gas.bitLength() <= 64, "Invalid exposure terms")
            val fee = price.multiply(gas)
            valid(uint(fee) && uint(value.add(fee)), "Exposure amount exceeds uint256")
            val digest = hex.formatHex(Hash.sha3(hex.parseHex(data.substring(2))))
            if (data == "0x") {
                valid(value.signum() > 0, "Native exposure requires positive principal")
                return EvmExposurePlan(dest, value, price, gas, fee, data, digest, null, null, null)
            }
            valid(value.signum() == 0 && transfer.matches(data), "Only exact ERC20 transfer is permitted in exposure fixture")
            val tokenRecipient = "0x" + data.substring(34,74)
            val units = BigInteger(data.substring(74),16)
            valid(tokenRecipient != "0x" + "0".repeat(40) && units.signum() > 0 && uint(units), "Invalid exposure token terms")
            return EvmExposurePlan(dest,value,price,gas,fee,data,digest,dest,tokenRecipient,units)
        }
        internal fun uint(n: BigInteger) = n.signum() >= 0 && n.bitLength() <= 256
        private fun valid(v: Boolean, message: String) {
            if (!v) throw EvmOutboundFields.invalid(message)
        }
    }
}

internal enum class ExposureFixtureOutcome { STOP_WITHOUT_SIGNING, SYNTHETIC_ACK, SYNTHETIC_UNKNOWN }
internal class ExposureFixtureStopped : IllegalStateException("Exposure fixture stops before any real signer or write")
