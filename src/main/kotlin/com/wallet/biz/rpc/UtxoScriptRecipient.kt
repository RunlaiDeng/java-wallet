package com.wallet.biz.rpc

import wf.bitcoin.javabitcoindrpcclient.BitcoindRpcClient.RawTransaction.Out.ScriptPubKey

/** Bitcoin Core 23+ no longer emits addresses; older forks may still emit it. */
internal object UtxoScriptRecipient {
    private val ambiguousTypes = setOf("multisig", "nulldata", "nonstandard", "witness_unknown")
    private val address = Regex("(?:[A-Za-z0-9]{1,24}:)?[A-Za-z0-9]{14,132}")

    /** A standard single watch destination, not a decoder or wallet ownership proof. */
    fun single(script: ScriptPubKey?): String? {
        if (script == null) return null
        return try {
            if (script.type()?.lowercase() in ambiguousTypes) return null
            if (script.mapLong("address") != null || script.mapBool("address") != null) return null
            val modern = script.mapStr("address")
            if (modern != null && !wellFormed(modern)) return null
            val historical = script.addresses().orEmpty()
            if (historical.size > 1) return null
            val old = historical.singleOrNull()
            if (historical.isNotEmpty() && (old == null || !wellFormed(old))) return null
            if (modern != null && old != null && modern != old) return null
            modern ?: old
        } catch (_: RuntimeException) {
            // A node's malformed legacy array must not look like a paid output.
            null
        }
    }

    private fun wellFormed(value: String): Boolean =
        value.length <= 157 && address.matches(value)
}
