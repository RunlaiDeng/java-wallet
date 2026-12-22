package com.wallet.hsm.env

import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties(prefix = "keystore")
open class KeyStoreProperties {
    var enabled: Boolean = false
    var dir: String = "./data/keystores"
    var password: String = ""
    var eosDepositAddress: String? = null
}
