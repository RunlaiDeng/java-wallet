package com.wallet.test.ui

import com.wallet.biz.config.WalletProperties
import com.wallet.biz.observation.EvmCallSimulation
import tools.jackson.databind.json.JsonMapper
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.TimeUnit

/** Optional local EVM oracle. No external peer, imported key, deployment or transaction. */
object EvmSimulationFixture {
    @JvmStatic
    fun main(args: Array<String>) {
        val executable = File(requireNotNull(System.getenv("GETH_EXECUTABLE")) { "Set GETH_EXECUTABLE" })
        require(executable.isAbsolute && executable.canExecute())
        val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val url = "http://127.0.0.1:$port/"
        val dir = Files.createTempDirectory("wallet-geth-dev").toFile()
        try {
            val process = ProcessBuilder(executable.path, "--dev", "--nodiscover", "--maxpeers", "0",
                "--http", "--http.addr", "127.0.0.1", "--http.port", port.toString(), "--http.api", "eth",
                "--authrpc.port", "0", "--ipcdisable", "--cache", "128", "--verbosity", "0")
                .directory(dir).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD).start()
            try {
                val sender = devAddress(url, process)
                val service = EvmCallSimulation(WalletProperties(
                    evmSimulation = WalletProperties.EvmSimulationProps(true, url, "1337")
                ))
                // The identity precompile returns the exact input, making silent omissions visible.
                val input = mapOf("chainId" to "1337", "expectedChainId" to "1337", "from" to sender,
                    "to" to "0x" + "0".repeat(39) + "4", "data" to "0x1234567890abcdef",
                    "valueWei" to "0", "gasLimit" to "100000")
                val results = listOf(
                    mapOf("gasPriceWei" to "30000000000"),
                    mapOf("maxFeePerGasWei" to "30000000000", "maxPriorityFeePerGasWei" to "1000000000")
                ).map { fee ->
                    val report = service.simulate(input + fee)
                    check(report["execution"] == "RETURNED" && report["returnData"] == input["data"])
                    check(report["budget"] == "SUFFICIENT" && report["blockNumber"] == "0")
                    check(report["kind"] == "UNKNOWN" && report.getValue("warnings").contains("UNKNOWN_CALL"))
                    report.getValue("blockHash")
                }
                check(results.distinct().size == 1)
                println("Geth dev chain verified both fee models on the same EIP-1898 block, without broadcasts.")
            } finally {
                process.destroy()
                if (!process.waitFor(10, TimeUnit.SECONDS)) process.destroyForcibly().waitFor()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun devAddress(url: String, process: Process): String {
        val request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(2))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString("""{"jsonrpc":"2.0","id":1,"method":"eth_accounts","params":[]}"""))
            .build()
        HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build().use { client ->
            repeat(100) {
                check(process.isAlive) { "Development node stopped before initialization" }
                try {
                    val response = client.send(request, HttpResponse.BodyHandlers.ofString())
                    val addresses = JsonMapper.builder().build().readTree(response.body())["result"]
                    check(addresses.isArray && addresses.size() == 1)
                    return addresses[0].asString()
                } catch (_: java.net.ConnectException) {
                    Thread.sleep(100)
                }
            }
        }
        error("Development node did not become ready")
    }
}
