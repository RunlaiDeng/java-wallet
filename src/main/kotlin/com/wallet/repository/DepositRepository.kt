package com.wallet.repository

import com.wallet.entity.domain.Deposit
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.data.querydsl.QuerydslPredicateExecutor

interface DepositRepository : JpaRepository<Deposit, Long>,
    QuerydslPredicateExecutor<Deposit> {
    // Group exact chain strings even under a case-insensitive MySQL collation.
    // MIN returns the original text inside that binary group; the grouped
    // length disambiguates trailing padding from dialect-specific casts.
    @Query("""
        select new com.wallet.repository.DepositDashboardBucket(
            min(d.chainType), year(d.createdAt), month(d.createdAt), count(d.id))
        from Deposit d
        group by cast(d.chainType as Binary(1020)), length(d.chainType), year(d.createdAt), month(d.createdAt)
    """)
    fun dashboardBuckets(): List<DepositDashboardBucket>

    fun findByIsUploadOrderByIdAsc(isUpload: Int, pageable: Pageable): List<Deposit>

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update Deposit d set d.isUpload = 1 where d.id = :id and d.isUpload = 0")
    fun acknowledgePending(@Param("id") id: Long): Int

    @Modifying
    @Query("update Deposit d set d.isUpload = 1 where d.id in :ids and d.isUpload = 0")
    fun acknowledgePendingBatch(@Param("ids") ids: Collection<Long>): Int

    @Modifying
    @Query("update Deposit d set d.confirmations = :confirmations where d.id = :id")
    fun refreshConfirmations(@Param("id") id: Long, @Param("confirmations") confirmations: Long): Int

    fun existsByIdAndIsUpload(id: Long, isUpload: Int): Boolean
}

/** One aggregate row per exact chain and stored calendar month. */
data class DepositDashboardBucket(val chain: String?, val year: Int?, val month: Int?, val entries: Long)
