package com.wallet.biz.signing

enum class SigningBackend {
    TOKENCORE,
    EXTERNAL;

    companion object {
        fun parse(raw: String?, defaultBackend: SigningBackend): SigningBackend {
            if (raw.isNullOrBlank()) return defaultBackend
            return when (raw.trim().uppercase(java.util.Locale.ROOT)) {
                "TOKENCORE" -> TOKENCORE
                "EXTERNAL" -> EXTERNAL
                else -> throw IllegalStateException("Invalid signing backend configuration")
            }
        }
    }
}
