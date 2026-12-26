package com.wallet.api.controller

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import org.consenlabs.tokencore.wallet.address.ReceiveAddressReview

/** A local address-only QR. Keep all embedded routing data in the canonical address. */
internal object ReceiveAddressQr {
    private val withhold = setOf("ZERO_ADDRESS", "SYSTEM_PROGRAM", "CHECK_DESTINATION_TAG", "CHECK_MEMO")

    fun review(fields: Map<String, String>): Map<String, String> {
        val result = ReceiveAddressReview.review(fields)
        if (result.getValue("warnings").split(',').any { it in withhold }) return result
        val matrix = QRCodeWriter().encode(result.getValue("address"), BarcodeFormat.QR_CODE, 0, 0,
            mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M, EncodeHintType.MARGIN to 4))
        val bits = buildString {
            for (y in 0 until matrix.height) {
                for (x in 0 until matrix.width) append(if (matrix[x, y]) '1' else '0')
            }
        }
        return result + ("qrModules" to bits)
    }
}
