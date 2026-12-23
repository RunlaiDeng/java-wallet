package com.wallet.test.ui

import com.wallet.WebApiApplication
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import java.math.BigDecimal
import java.sql.Timestamp
import java.util.concurrent.TimeUnit

/** Explicit opt-in browser harness. Starts the real wallet app on a disposable H2 database. */
object AdminDepositBrowserFixture {
    @JvmStatic
    fun main(args: Array<String>) {
        require(args.size == 1) { "Provide the browser test script" }
        val token = "synthetic-admin-deposit-browser"
        val baseId = 9_007_199_254_740_990L
        val amount = BigDecimal("42.250000000000000001")
        SpringApplicationBuilder(WebApiApplication::class.java).run(
            "--server.address=127.0.0.1", "--server.port=0",
            "--spring.datasource.url=jdbc:h2:mem:depositbrowser;MODE=MySQL;NON_KEYWORDS=USER;DB_CLOSE_DELAY=-1",
            "--spring.datasource.username=sa", "--spring.datasource.password=", "--spring.jpa.hibernate.ddl-auto=create-drop",
            "--wallet.scheduler.enabled=false", "--keystore.enabled=false", "--wallet.operations.withdraw-enabled=false",
            "--wallet.operations.key-export-enabled=false", "--wallet.operations.auto-create-hot-addresses=false"
        ).use { context ->
            val jdbc = context.getBean(JdbcTemplate::class.java)
            jdbc.execute("ALTER TABLE deposit ALTER COLUMN amount DECIMAL(64,18)")
            jdbc.execute("ALTER TABLE withdraw ALTER COLUMN amount DECIMAL(64,18)")
            jdbc.update("INSERT INTO white(ip) VALUES ('127.0.0.1')")
            jdbc.update("INSERT INTO user(id,name,access_token) VALUES (18,'browser-fixture',?)", token)
            jdbc.batchUpdate("INSERT INTO deposit(id,hash,address,chain_type,token_symbol,amount,created_at,is_upload) VALUES (?,?,?,?,?,?,?,0)",
                (1..110).map { i -> arrayOf<Any?>(baseId+i,
                    when (i) { 110 -> "needle%_Literal"; 109 -> "needlexYLiteral"; else -> "history-$i" },
                    if (i==110) "<b>literal</b>" else "recipient-$i", if (i%2==0) "CHAIN_ALPHA" else "CHAIN_BETA", "FIXTURE",
                    if (i==110) amount else BigDecimal("1.25"), Timestamp.valueOf(if (i==1) "2026-01-01 00:00:00" else "2026-02-01 00:00:00")) })
            jdbc.batchUpdate("INSERT INTO address(id,address,chain_type,wallet_code,auto_collect,created_at) VALUES (?,?,?,?,?,?)",
                (1..110).map { i -> arrayOf<Any?>(baseId+i,
                    when (i) { 110 -> "needle%_Literal"; 109 -> "needlexYLiteral"; else -> "address-$i" },
                    if (i%2==0) "CHAIN_ALPHA" else "CHAIN_BETA", if (i==110) "<b>reference</b>" else "reference-$i",
                    i%2, Timestamp.valueOf(if (i==1) "2026-01-01 00:00:00" else "2026-02-01 00:00:00")) })
            jdbc.batchUpdate("INSERT INTO withdraw(id,hash,from_address,to_address,chain_type,token_symbol,amount,withdraw_type,created_at) VALUES (?,?,?,?,?,?,?,?,?)",
                (1..110).map { i -> arrayOf<Any?>(baseId+i,
                    when (i) { 110 -> "needle%_Literal"; 109 -> "needlexYLiteral"; else -> "history-$i" },
                    "sender-$i", if (i==110) "<b>literal</b>" else "recipient-$i", "CHAIN_ALPHA", "FIXTURE",
                    when (i) { 110 -> amount; 109 -> BigDecimal("2"); else -> BigDecimal("10") },
                    100+(i%3)*100, Timestamp.valueOf(if (i==1) "2026-01-01 00:00:00" else "2026-02-01 00:00:00")) })
            val port = requireNotNull((context as ServletWebServerApplicationContext).webServer).port
            val process = ProcessBuilder("node", args[0]).inheritIO().apply {
                environment()["WALLET_BROWSER_FIXTURE_URL"] = "http://127.0.0.1:$port"
                environment()["WALLET_BROWSER_FIXTURE_TOKEN"] = token
            }.start()
            try {
                check(process.waitFor(150, TimeUnit.SECONDS)) { "Browser fixture timed out" }
                check(process.exitValue() == 0) { "Browser verification failed" }
                check(jdbc.queryForObject("SELECT COUNT(*) FROM deposit WHERE is_upload=0", Long::class.java) == 110L)
                check(jdbc.queryForObject("SELECT COUNT(*) FROM address WHERE auto_collect=1", Long::class.java) == 55L)
                check(jdbc.queryForObject("SELECT COUNT(*) FROM address WHERE auto_collect=0", Long::class.java) == 55L)
                check(jdbc.queryForObject("SELECT COUNT(*) FROM withdraw WHERE withdraw_type=100", Long::class.java) == 36L)
                check(jdbc.queryForObject("SELECT COUNT(*) FROM withdraw WHERE withdraw_type=200", Long::class.java) == 37L)
                check(jdbc.queryForObject("SELECT COUNT(*) FROM withdraw WHERE withdraw_type=300", Long::class.java) == 37L)
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
        }
    }
}
