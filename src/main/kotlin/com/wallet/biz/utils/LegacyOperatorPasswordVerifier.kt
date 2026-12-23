/*
 * Adapted from Apache Commons Codec 1.16.0 Md5Crypt and B64.
 * Copyright 2002-2023 The Apache Software Foundation.
 * SPDX-License-Identifier: Apache-2.0
 *
 * Modified for this application's historical empty-prefix format, verification
 * only, no salt/hash generation API. See licenses/THIRD-PARTY.md and the
 * accompanying Commons Codec LICENSE and NOTICE.
 */
package com.wallet.biz.utils

import java.nio.charset.StandardCharsets.US_ASCII
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest

/** Existing legacy records only; a successful login immediately upgrades to PBKDF2. */
internal object LegacyOperatorPasswordVerifier {
    private const val ALPHABET = "./0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
    private val initialSalt = Regex("^[./a-zA-Z0-9]{1,8}")

    fun matches(raw: String, encoded: String, storedSalt: String?): Boolean {
        val salt = storedSalt?.let { initialSalt.find(it)?.value } ?: return false
        val prefix = "$salt\$"
        if (!encoded.startsWith(prefix) || encoded.length != prefix.length + 22 ||
            encoded.substring(prefix.length).any { it !in ALPHABET }) return false
        // Do not revive empty or impractically large historical passwords.
        if (raw.isEmpty() || raw.length > 4096) return false
        val input = raw.toByteArray(UTF_8)
        return try {
            if (input.size > 4096) false else {
                val candidate = historicalVerifier(input, salt)
                try {
                    MessageDigest.isEqual(encoded.toByteArray(US_ASCII), candidate)
                } finally {
                    candidate.fill(0)
                }
            }
        } catch (_: java.security.GeneralSecurityException) {
            false
        } finally {
            input.fill(0)
        }
    }

    private fun historicalVerifier(input: ByteArray, salt: String): ByteArray {
        val saltBytes = salt.toByteArray(US_ASCII)
        val main = MessageDigest.getInstance("MD5")
        val round = MessageDigest.getInstance("MD5")
        main.update(input)
        // The old wallet passed an empty magic prefix, not "$1$" or "$apr1$".
        main.update(saltBytes)
        round.update(input)
        round.update(saltBytes)
        round.update(input)
        val alternate = round.digest()
        var left = input.size
        while (left > 0) {
            val count = minOf(left, alternate.size)
            main.update(alternate, 0, count)
            left -= count
        }
        alternate.fill(0)
        var bits = input.size
        while (bits != 0) {
            main.update(if (bits and 1 != 0) 0.toByte() else input[0])
            bits = bits ushr 1
        }
        var digest = main.digest()
        try {
            repeat(1000) { i ->
                val odd = i and 1 != 0
                round.update(if (odd) input else digest)
                if (i % 3 != 0) round.update(saltBytes)
                if (i % 7 != 0) round.update(input)
                round.update(if (odd) digest else input)
                val next = round.digest()
                digest.fill(0)
                digest = next
            }
            fun b(value: Byte) = value.toInt() and 255
            return buildString(salt.length + 23) {
                append(salt)
                append('$')
                fun add(a: Int, c: Int, d: Int, length: Int) {
                    var value = (a shl 16) or (c shl 8) or d
                    repeat(length) {
                        append(ALPHABET[value and 63])
                        value = value ushr 6
                    }
                }
                add(b(digest[0]), b(digest[6]), b(digest[12]), 4)
                add(b(digest[1]), b(digest[7]), b(digest[13]), 4)
                add(b(digest[2]), b(digest[8]), b(digest[14]), 4)
                add(b(digest[3]), b(digest[9]), b(digest[15]), 4)
                add(b(digest[4]), b(digest[10]), b(digest[5]), 4)
                add(0, 0, b(digest[11]), 2)
            }.toByteArray(US_ASCII)
        } finally {
            digest.fill(0)
        }
    }
}
