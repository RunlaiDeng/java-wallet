package com.wallet.repository

import com.wallet.entity.domain.Token
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.data.querydsl.QuerydslPredicateExecutor

interface TokenRepository : JpaRepository<Token, Long>,
    QuerydslPredicateExecutor<Token> {
    // Preserve exact chain/symbol spelling. Group in Java, not in the database's
    // potentially case-insensitive collation; other token fields are not needed.
    @Query("select t.chainType as chainType, t.tokenSymbol as tokenSymbol from Token t")
    fun findCatalogPairs(): List<CatalogTokenPair>
}

interface CatalogTokenPair {
    val chainType: String?
    val tokenSymbol: String?
}
