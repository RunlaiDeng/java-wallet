package com.wallet.api.controller

import com.wallet.entity.domain.Config
import java.util.Date

/** Explicit response shape; never mutate a stored Config entity to redact a display value. */
data class AdminConfigView(
    val id: Long?,
    val configKey: String?,
    val configValue: String?,
    val configGroup: String?,
    val description: String?,
    val createdAt: Date?,
    val updatedAt: Date?
)

internal object AdminConfigRedaction {
    const val MASK = "****"

    // Only reviewed non-credential setting values can be read back. Unknown
    // keys, connection URLs, and notification salts are write-only by default.
    private val readableLegacy = setOf(
        "ETH_SCAN_BACK", "ETH_GAS_LEVEL", "BTC_SCAN_BACK", "BTC_GAS_LEVEL",
        "GAS_PROP", "LOG_LEVEL", "ERROR_LEVEL", "TRX_SCAN_BACK", "DEPOSIT_NOTIFY_MODE",
        "SCHEDULER_DEPOSIT_SCAN_ENABLED", "SCHEDULER_DEPOSIT_SCAN_MS",
        "SCHEDULER_CHAIN_SYNC_ENABLED", "SCHEDULER_CHAIN_SYNC_MS",
        "SCHEDULER_SWEEP_ENABLED", "SCHEDULER_SWEEP_MS",
        "SCHEDULER_FEE_SUPPLY_ENABLED", "SCHEDULER_FEE_SUPPLY_MS",
        "SWEEP_ENABLED", "SWEEP_TO_ADDRESS", "SWEEP_MIN_AMOUNT",
        "WITHDRAW_ENABLED", "WITHDRAW_MAX_AUTO_AMOUNT", "WITHDRAW_DAILY_LIMIT",
        "FEE_SUPPLY_ENABLED", "FEE_SUPPLY_FROM_ADDRESS", "FEE_SUPPLY_MIN_GAS_BALANCE"
    )

    fun protectedLegacy(key: String?): Boolean = key == null || key !in readableLegacy

    fun legacyRpcEndpoint(key: String?): Boolean =
        key != null && (key.endsWith("_RPC_URL") || key == "TRX_API_URL" || key == "ETH_GAS_FALLBACK_URL")

    // A URL is not safe to display in pieces: opaque credentials can live in
    // the host, path, user info or query. Blank values disclose only absence.
    fun mask(value: String?): String? = value?.let { if (it.isEmpty()) "" else MASK }

    fun legacyView(config: Config): AdminConfigView = AdminConfigView(
        config.id, config.configKey,
        if (protectedLegacy(config.configKey)) mask(config.configValue) else config.configValue,
        config.configGroup, config.description, config.createdAt, config.updatedAt
    )
}
