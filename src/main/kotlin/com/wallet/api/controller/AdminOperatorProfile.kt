package com.wallet.api.controller

import java.util.Date

/** Own-profile metadata only; credentials and password verifiers stay server-side. */
data class AdminOperatorProfile(
    val id: Long?,
    val name: String?,
    val createdAt: Date?,
    val updatedAt: Date?
)
