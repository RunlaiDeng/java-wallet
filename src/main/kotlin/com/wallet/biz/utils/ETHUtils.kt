package com.wallet.biz.utils

import com.wallet.biz.domain.DecodedTransferInput
import com.wallet.biz.domain.dict.ErrorCode
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.outbound.EvmOutboundFields
import com.wallet.biz.rpc.EthRpc
import com.wallet.biz.rpc.RpcClient
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Component
import org.web3j.abi.FunctionEncoder
import org.web3j.abi.TypeReference
import org.web3j.abi.datatypes.Address
import org.web3j.abi.datatypes.Bool
import org.web3j.abi.datatypes.Function
import org.web3j.abi.datatypes.Type
import org.web3j.abi.datatypes.generated.Uint256
import org.web3j.protocol.core.DefaultBlockParameter
import org.web3j.protocol.core.DefaultBlockParameterName
import org.web3j.protocol.core.DefaultBlockParameterNumber
import org.web3j.protocol.core.methods.request.Transaction
import java.math.BigDecimal
import java.math.BigInteger

@Component
class ETHUtils {

    private fun createTransferFunctionData(functionName: String, params: List<Type<*>>): String {
        val function = Function(
            functionName,
            params,
            listOf<TypeReference<*>>(object : TypeReference<Bool>() {})
        )
        return FunctionEncoder.encode(function)
    }

    private fun createViewFunctionData(functionName: String, params: List<Type<*>>): String {
        val function = Function(
            functionName,
            params,
            listOf<TypeReference<*>>(object : TypeReference<Uint256>() {})
        )
        return FunctionEncoder.encode(function)
    }

    private fun ethCall(
        functionName: String, contractAddress: String, params: List<Type<*>>,
        rpc: EthRpc = rpcClient.ethRpc(), block: DefaultBlockParameter = DefaultBlockParameterName.PENDING
    ): String? {
        val data = createViewFunctionData(functionName, params)
        return rpc.handleError(
            rpc.ethCall(
                Transaction.createEthCallTransaction(contractAddress, contractAddress, data),
                block
            ).send()
        ).value
    }

    fun estimateContractGasWithMaxBalance(from: String, to: String, tokenAddress: String): Long {
        val tokenBalance = getContractBalance(tokenAddress, from)
        return estimateContractGas(from, to, tokenBalance, tokenAddress)
    }

    fun estimateContractGas(from: String, to: String, amount: BigDecimal, tokenAddress: String): Long {
        val decimals = getETHContractDecimals(tokenAddress)
        val data = createContractTransferData(amount, to, decimals)
        return estimateGas(from, tokenAddress, data)
    }

    fun estimateGas(from: String, to: String, data: String): Long {
        val rpc = rpcClient.ethRpc()
        val estimateGasTx = Transaction.createEthCallTransaction(from, to, data)
        val res = rpc.handleError(rpc.ethEstimateGas(estimateGasTx).send())
        return res.amountUsed.toLong()
    }

    fun getETHContractDecimals(contractAddress: String): Int {
        val value = ethCall("decimals", contractAddress, listOf())
        if (value == "0x" || value.isNullOrBlank()) return 0
        return try {
            value.removePrefix("0x").toBigInteger(16).toInt()
        } catch (e: NumberFormatException) {
            0
        }
    }

    fun getEthContractBalanceNoDivide(contractAddress: String, address: String): BigDecimal {
        val value = ethCall("balanceOf", contractAddress, listOf(Address(address)))
        if (value == "0x" || value.isNullOrBlank()) return BigDecimal.ZERO
        return BigDecimal(BigInteger(value.replace("0x", ""), 16).toString())
    }

    fun getContractBalance(contractAddress: String, address: String): BigDecimal {
        val amount = getEthContractBalanceNoDivide(contractAddress, address)
        val decimals = getETHContractDecimals(contractAddress)
        if (decimals == 0) return amount
        return amount.divide(BigDecimal.TEN.pow(decimals))
    }

    /** Strict read-only balance endpoint: ABI words must distinguish zero from no observation. */
    fun getObservedContractBalance(tokenAddress: String, holder: String): BigDecimal {
        val token = EvmOutboundFields.address(tokenAddress)
        val account = EvmOutboundFields.address(holder)
        return try {
            val rpc = rpcClient.ethRpc()
            val units = getWithdrawalTokenBalance(rpc, token, account)
            val decimals = getWithdrawalTokenDecimals(rpc, token)
            units.toBigDecimal().movePointLeft(decimals)
        } catch (_: Exception) {
            throw EvmOutboundFields.unavailable("ERC-20 balance could not be verified from the configured node")
        }
    }

    fun getBalance(address: String): BigDecimal = getBalanceWei(address).toBigDecimal().divide(BigDecimal.TEN.pow(18))

    fun getBalanceWei(address: String): BigInteger = getBalanceWei(rpcClient.ethRpc(), address)

    fun getBalanceWei(rpc: EthRpc, address: String): BigInteger {
        return rpc.handleError(
            rpc.ethGetBalance(address, DefaultBlockParameterName.PENDING).send()
        ).balance
    }

    /** Outgoing transactions must not assume zero decimals when token metadata is missing. */
    fun getWithdrawalTokenDecimals(rpc: EthRpc, contractAddress: String): Int =
        decodeTokenDecimals(ethCall("decimals", contractAddress, emptyList(), rpc))

    fun getObservedTokenDecimals(rpc: EthRpc, contractAddress: String, blockNumber: BigInteger): Int =
        decodeTokenDecimals(ethCall("decimals", contractAddress, emptyList(), rpc, DefaultBlockParameterNumber(blockNumber)))

    private fun decodeTokenDecimals(encoded: String?): Int {
        val value = decodeWithdrawalWord(encoded)
        if (value.bitLength() > 8) throw invalidWithdrawalWord()
        return value.toInt()
    }

    fun getWithdrawalTokenBalance(rpc: EthRpc, contractAddress: String, address: String): BigInteger =
        decodeWithdrawalWord(ethCall("balanceOf", contractAddress, listOf(Address(address)), rpc))

    internal fun decodeWithdrawalWord(value: String?): BigInteger {
        if (value == null || !abiWord.matches(value)) throw invalidWithdrawalWord()
        return BigInteger(value.substring(2), 16)
    }

    private fun invalidWithdrawalWord() =
        BizException(ErrorCode.API_NETWORK_BUSY.code, "Invalid token metadata or balance from node")

    fun decodeTransferInput(inputData: String): DecodedTransferInput {
        val i = DecodedTransferInput()
        try {
            i.methodID = inputData.substring(0, 10)
            val rawHex = inputData.substring(10, 74).removePrefix("0x").removePrefix("0X")
            i.to = "0x${rawHex.substring(24)}"
            val valueHex = inputData.substring(74).removePrefix("0x").removePrefix("0X")
            i.value = BigInteger(valueHex, 16)
            i.pass = true
        } catch (e: Exception) {
            i.pass = false
        }
        return i
    }

    fun createContractTransferData(amount: BigDecimal, to: String, decimals: Int): String {
        if (decimals !in 0..255) throw invalidWithdrawalWord()
        return createContractTransferData(AmountUnits.uint256(amount, decimals, "amount"), to)
    }

    fun createContractTransferData(amountUnits: BigInteger, to: String): String =
        createTransferFunctionData("transfer", listOf(Address(to), Uint256(amountUnits)))

    private val abiWord = Regex("0x[0-9a-fA-F]{64}")

    @Autowired
    lateinit var rpcClient: RpcClient
}
