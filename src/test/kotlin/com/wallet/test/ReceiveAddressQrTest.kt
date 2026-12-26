package com.wallet.test

import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.wallet.api.controller.ReceiveAddressQr
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import kotlin.math.sqrt

class ReceiveAddressQrTest {
    private fun receive(family: String, address: String, network: String = "MAINNET") =
        ReceiveAddressQr.review(mapOf("family" to family, "network" to network, "address" to address))

    @Test
    fun `decoding scaled browser modules preserves the complete canonical address and routing`() {
        for (request in listOf(
            receive("XRP", "X7CVZEg12VpRRQC7Q4haXEkEtncrsp3zAArbDLm7cg8Ntfr"),
            receive("BITCOIN", "BC1QW508D6QEJXTDG4Y5R3ZARVARY0C5XW7KV8F3T4"),
            receive("TON", "EQDKbjIcfM6ezt8KjKJJLshZJJSqX7XOA4ff-W72r5gqPrHF"),
            receive("XDC", "0x5aAeb6053F3E94C9b9A09f33669435E7Ef1BeAed", "50")
        )) {
            val bits = request.getValue("qrModules")
            val n = sqrt(bits.length.toDouble()).toInt()
            assertThat(n * n).isEqualTo(bits.length)
            val width = n * 5
            val pixels = IntArray(width * width) { i ->
                if (bits[(i / width / 5) * n + (i % width / 5)] == '1') 0x000000 else 0xffffff
            }
            val image = BinaryBitmap(HybridBinarizer(RGBLuminanceSource(width, width, pixels)))
            assertThat(QRCodeReader().decode(image).text).isEqualTo(request.getValue("address"))
        }
    }

    @Test
    fun `do not encode incomplete routing or unusable destinations`() {
        for (review in listOf(
            receive("XRP", "rhCbJaTnphB8wuYDT6ksStRPZ1oNEAw8A9"),
            receive("STELLAR", "GBSMGCAV74TNLRFP7DQRE5FDR3LN2BKTASO2JQIDOKUVOW32O5UQSZWQ"),
            receive("EVM", "0x" + "0".repeat(40), "1"),
            receive("SOLANA", "1".repeat(32))
        )) assertThat(review).doesNotContainKey("qrModules")
    }
}
