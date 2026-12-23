package com.wallet.biz.xservice.impl

import com.wallet.biz.domain.exception.BizException
import com.wallet.biz.service.*
import com.wallet.biz.xservice.AdminXService
import com.wallet.entity.domain.*
import com.wallet.biz.utils.OperatorPasswords
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Service

@Service
class AdminXServiceImpl : AdminXService {

    override fun getAddrList(): List<Address> {
        return addressService.findAll()
    }

    override fun getSysConfigList(): List<Config> {
        return configService.findAll()
    }

    override fun login(name: String, password: String): String {
        val invalid = { BizException(-1, "用户名密码错误") }
        val user = userService.getByName(name) ?: throw invalid()
        val encoded = user.password ?: throw invalid()
        if (!OperatorPasswords.matches(password, encoded, user.salt)) throw invalid()
        val accessToken = user.accessToken?.takeIf(String::isNotBlank) ?: throw invalid()
        val tokenOwner = userService.getByToken(accessToken) ?: throw invalid()
        if (tokenOwner.id != user.id) throw invalid()
        if (!OperatorPasswords.isModern(encoded)) {
            user.password = OperatorPasswords.encode(password)
            user.salt = null
            userService.save(user)
        }
        return accessToken
    }

    override fun getWhiteList(): List<White> {
        return whiteService.findAll()
    }

    override fun getAddrAdminList(): List<AddressAdmin> {
        return addressAdminService.findAll()
    }

    override fun getTransactionList(): List<Deposit> {
        return depositService.findAll()
    }

    override fun getWithdrawList(): List<Withdraw> {
        return withdrawService.findAll()
    }

    override fun getBlockHeightList(): List<BlockHeight> {
        return blockHeightService.findAll()
    }

    override fun getTokenList(): List<Token> {
        return walletTokenService.findAll()
    }

    override fun getDashboard(): Map<String, Any> = dashboardStatistics.snapshot()

    override fun addAddrAdmin(type: Int, address: String, chainType: String) {
        val addrAdmin = AddressAdmin()
        if (type != 200) {
            val find = Address()
            find.address = address
            val wAddr = addressService.findByBean(find).firstOrNull()
                ?: throw BizException(-1, "添加热钱包或者gas钱包必须是在本钱包有生成过的地址")
            addrAdmin.walletCode = wAddr.walletCode
            addressService.delete(wAddr.id)
        }
        addrAdmin.address = address
        addrAdmin.addressType = type
        addrAdmin.chainType = chainType
        addressAdminService.save(addrAdmin)
    }

    override fun delAddrAdmin(id: Long) {
        addressAdminService.del(id)
    }

    override fun editAddrAdmin(walletAddressAdmin: AddressAdmin) {
        addressAdminService.update(walletAddressAdmin)
    }

    override fun editToken(walletToken: Token) {
        walletTokenService.update(walletToken)
    }

    override fun delToken(id: Long) {
        return walletTokenService.del(id)
    }

    override fun editBlockHeight(walletBlockHeight: BlockHeight) {
        blockHeightService.update(walletBlockHeight)
    }

    override fun delBlockHeight(id: Long) {
        blockHeightService.del(id)
    }

    override fun editConfig(config: Config) {
        configService.update(config)
    }

    override fun delConfig(id: Long) {
        configService.del(id)
    }

    override fun editWhite(white: White) {
        whiteService.update(white)
    }

    override fun delWhite(id: Long) {
        whiteService.del(id)
    }

    @Autowired lateinit var dashboardStatistics: AdminDashboardStatistics

    @Autowired lateinit var addressAdminService: AddressAdminService
    @Autowired lateinit var depositService: DepositService
    @Autowired lateinit var withdrawService: WithdrawService
    @Autowired lateinit var blockHeightService: BlockHeightService
    @Autowired lateinit var walletTokenService: TokenService
    @Autowired lateinit var addressService: AddressService
    @Autowired lateinit var configService: ConfigService
    @Autowired lateinit var userService: UserService
    @Autowired lateinit var whiteService: WhiteService
}
