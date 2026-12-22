package com.wallet.test

import com.wallet.biz.cache.CacheService
import com.wallet.biz.config.WalletProperties
import com.wallet.biz.domain.dict.ErrorCode
import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.domain.po.SendPo
import com.wallet.biz.outbound.WithdrawalPolicyGuard
import com.wallet.biz.service.AddressService
import com.wallet.biz.service.TokenService
import com.wallet.biz.utils.ETHUtils
import com.wallet.biz.xservice.impl.WalletXServiceImpl
import com.wallet.entity.domain.Address
import com.wallet.entity.domain.Token
import com.wallet.repository.WalletChainConfigRepository
import com.wallet.repository.WalletWithdrawConfigRepository
import java.math.BigDecimal
import java.math.BigInteger
import org.assertj.core.api.Assertions.assertThat
import org.consenlabs.tokencore.wallet.model.ChainType
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.Mockito.mock
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`

/** Calls the actual withdrawal service entry point with local mocks; never opens an RPC or signer. */
class EvmWithdrawalEntryPointTest {
    private val nativeFee = BigInteger("21000000000000")
    private val from = "0x0000000000000000000000000000000000000001"
    private val recipient = "0x0000000000000000000000000000000000000002"
    private val tokenContract = "0x0000000000000000000000000000000000000003"

    @Test
    fun `actual native route rejects balance covering only fee before nonce or signing`() {
        val wallet = mockedWallet(nativeWei = nativeFee)
        val error = assertThrows<BizException> { wallet.send(request(null, BigDecimal("0.000000000000000001"))) }
        assertThat(error.code).isEqualTo(ErrorCode.INSUFFICIENT_BALANCE.code)
        verifyNoInteractions(wallet.cacheService)
    }

    @Test
    fun `actual ERC20 route rejects insufficient token balance even with native gas`() {
        val wallet = mockedWallet(nativeFee, tokenUnits = BigInteger("1999999"))
        val error = assertThrows<BizException> { wallet.send(request("FIXTURE", BigDecimal("2"))) }
        assertThat(error.code).isEqualTo(ErrorCode.INSUFFICIENT_BALANCE.code)
        verifyNoInteractions(wallet.cacheService)
    }

    @Test
    fun `actual ERC20 route rejects insufficient wei even with exact token principal`() {
        val wallet = mockedWallet(nativeFee.subtract(BigInteger.ONE), tokenUnits = BigInteger("2000000"))
        val error = assertThrows<BizException> { wallet.send(request("FIXTURE", BigDecimal("2"))) }
        assertThat(error.code).isEqualTo(ErrorCode.INSUFFICIENT_BALANCE.code)
        verifyNoInteractions(wallet.cacheService)
    }

    @Test
    fun `actual ERC20 route requires representable atomic units before signing`() {
        val wallet = mockedWallet(nativeFee, tokenUnits = BigInteger("2000000"))
        val error = assertThrows<BizException> { wallet.send(request("FIXTURE", BigDecimal("1.23456789"))) }
        assertThat(error.code).isEqualTo(ErrorCode.ERROR_PARAM.code)
        verifyNoInteractions(wallet.cacheService)
    }

    @Test
    fun `exact Native principal plus fee boundary reaches nonce stage but not signer or network`() {
        val wallet = mockedWallet(nativeFee.add(BigInteger.ONE))
        val stop = IllegalStateException("test stops at nonce stage")
        `when`(wallet.cacheService.getETHNonce(from)).thenThrow(stop)
        assertThat(assertThrows<IllegalStateException> {
            wallet.send(request(null, BigDecimal("0.000000000000000001")))
        }).isSameAs(stop)
    }

    private fun mockedWallet(nativeWei: BigInteger, tokenUnits: BigInteger? = null) = WalletXServiceImpl().apply {
        walletProperties = WalletProperties().also { it.operations.withdrawEnabled = true }
        withdrawalPolicyGuard = WithdrawalPolicyGuard(
            mock(WalletChainConfigRepository::class.java), mock(WalletWithdrawConfigRepository::class.java)
        )
        addressService = mock(AddressService::class.java) { call ->
            check(call.method.name == "findByBean")
            listOf(Address().apply {
                address = from
                walletCode = "fixture-wallet-no-keys"
                chainType = ChainType.ETHEREUM
            })
        }
        ethUtils = object : ETHUtils() {
            override fun getBalanceWei(address: String): BigInteger {
                check(address == from)
                return nativeWei
            }

            override fun getWithdrawalTokenDecimals(contractAddress: String): Int {
                check(contractAddress == tokenContract)
                return 6
            }

            override fun getWithdrawalTokenBalance(contractAddress: String, address: String): BigInteger {
                check(contractAddress == tokenContract && address == from)
                return checkNotNull(tokenUnits)
            }
        }
        cacheService = mock(CacheService::class.java)
        walletTokenService = mock(TokenService::class.java) { call ->
            check(call.method.name == "getByBean" && tokenUnits != null)
            listOf(Token().apply {
                chainType = ChainType.ETHEREUM
                tokenSymbol = "FIXTURE"
                tokenAddress = tokenContract
                gasLimit = 21000L
            })
        }
        // Deliberately do not initialize rpcClient or hsmRequest. Any attempt to
        // reach one of them fails the test before network access is possible.
    }

    private fun request(token: String?, quantity: BigDecimal) = SendPo().apply {
        chain = ChainType.ETHEREUM
        from = this@EvmWithdrawalEntryPointTest.from
        to = recipient
        amount = quantity
        symbol = token
        gas = 1
        gasLimit = 21000L
    }
}
