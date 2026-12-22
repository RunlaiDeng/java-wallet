package com.wallet

import com.wallet.biz.config.WalletProperties
import com.wallet.biz.utils.OperatorPasswords
import java.nio.CharBuffer
import com.wallet.hsm.env.KeyStoreProperties
import org.springframework.boot.SpringApplication
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.context.properties.EnableConfigurationProperties

/** 
 * Created by pie on 2019-04-11 15: 53. 
 */
@SpringBootApplication
@EnableConfigurationProperties(WalletProperties::class, KeyStoreProperties::class)
open class WebApiApplication

fun main(args: Array<String>) {
    if (args.contentEquals(arrayOf("--hash-operator-password"))) {
        val console = System.console() ?: error("An interactive terminal is required")
        val password = console.readPassword("Operator password (at least 12 characters): ") ?: error("No password entered")
        try {
            require(password.size >= 12) { "Enter at least 12 characters" }
            console.writer().println(OperatorPasswords.encode(CharBuffer.wrap(password)))
        } finally {
            password.fill('\u0000')
        }
        return
    }
    SpringApplication.run(WebApiApplication::class.java, *args)
}
