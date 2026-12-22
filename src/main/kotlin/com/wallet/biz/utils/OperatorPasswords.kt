package com.wallet.biz.utils

import org.apache.commons.codec.digest.Md5Crypt
import org.springframework.security.crypto.password.Pbkdf2PasswordEncoder
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest

/** New password records use the standard Spring Security encoder. */
internal object OperatorPasswords {
    private const val PREFIX = "{pbkdf2@SpringSecurity_v5_8}"
    private val encoder = Pbkdf2PasswordEncoder.defaultsForSpringSecurity_v5_8()

    fun encode(raw: CharSequence): String = PREFIX + encoder.encode(raw)
    fun isModern(encoded: String): Boolean = encoded.startsWith(PREFIX)

    fun matches(raw: String, encoded: String, salt: String?): Boolean {
        if (isModern(encoded)) {
            return runCatching { encoder.matches(raw, encoded.removePrefix(PREFIX)) }.getOrDefault(false)
        }
        if (salt.isNullOrEmpty()) return false
        val candidate = runCatching { Md5Crypt.md5Crypt(raw.toByteArray(UTF_8), salt, "") }.getOrNull() ?: return false
        return MessageDigest.isEqual(candidate.toByteArray(UTF_8), encoded.toByteArray(UTF_8))
    }
}
