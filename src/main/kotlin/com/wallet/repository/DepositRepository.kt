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
