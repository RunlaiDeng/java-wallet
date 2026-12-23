package com.wallet.biz.token

import com.wallet.repository.TokenRepository
import org.springframework.stereotype.Service

/** Catalog membership is configuration, not evidence of a functional chain adapter. */
@Service
class TokenCatalogService(
    private val tokenRepository: TokenRepository
) {
    data class Snapshot(
        val chains: Set<String>,
        val symbols: Set<String>,
        val symbolsByChain: Map<String, Set<String>>
    )

    fun snapshot(): Snapshot {
        val symbols = sortedSetOf<String>()
        val groups = sortedMapOf<String, MutableSet<String>>()
        // Both old independent dimensions and exact per-chain pairs come from
        // a single query rather than two potentially different catalog snapshots.
        tokenRepository.findCatalogPairs().forEach { row ->
            val symbol = row.tokenSymbol?.takeIf(String::isNotBlank)
            val chain = row.chainType?.takeIf(String::isNotBlank)
            if (symbol != null) symbols.add(symbol)
            if (chain != null) {
                val chainSymbols = groups.getOrPut(chain) { sortedSetOf() }
                if (symbol != null) chainSymbols.add(symbol)
            }
        }
        return Snapshot(groups.keys.toSet(), symbols.toSet(), groups.mapValues { it.value.toSet() })
    }

    fun distinctChains(): Set<String> = snapshot().chains

    fun distinctSymbols(): Set<String> = snapshot().symbols
}
