package com.wallet.test

import com.wallet.biz.config.WalletProperties
import com.wallet.biz.outbound.EvmDurableCoordinator
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Statement
import javax.sql.DataSource
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

/** Startup-only JDBC metadata. No ledger operation, wallet credentials, or network client. */
class EvmDurableSchemaReadinessTest {
    @Test
    fun `canonical full-column unique identities permit startup`() {
        coordinator(indexes).verifyDurableSchema()
    }

    @Test
    fun `startup refuses every missing primary key and the missing scoped uniqueness constraint`() {
        for ((identity, rows) in indexes.groupBy { it.table to it.name }) {
            val exception = assertThrows<IllegalStateException> {
                coordinator(indexes - rows.toSet()).verifyDurableSchema()
            }
            assertThat(exception.message).contains(identity.first, "unique")
        }
    }

    @Test
    fun `prefix or wider unique indexes do not substitute for an exact identity`() {
        val scope = indexes.filter { it.name == "actor_scope" }
        val others = indexes - scope.toSet()
        val prefix = scope.map { if (it.column == "idempotency_key") it.copy(prefixLength = 16) else it }
        val wider = scope + Index("wallet_outbound_intent", "actor_scope", "purpose", 4)
        val nonUnique = scope.map { it.copy(unique = false) }
        for (incorrect in listOf(prefix, wider, nonUnique)) {
            assertThat(assertThrows<IllegalStateException> {
                coordinator(others + incorrect).verifyDurableSchema()
            }.message).contains("wallet_outbound_intent", "unique")
        }
    }

    private fun coordinator(rows: List<Index>): EvmDurableCoordinator {
        val source = mock(DataSource::class.java)
        val connection = mock(Connection::class.java)
        val statement = mock(Statement::class.java)
        `when`(source.connection).thenReturn(connection)
        `when`(connection.createStatement()).thenReturn(statement)
        `when`(statement.executeQuery(org.mockito.ArgumentMatchers.anyString())).thenAnswer { call ->
            val sql: String = call.getArgument(0)
            when {
                "information_schema.TABLES" in sql -> result(indexes.map { it.table }.distinct().map {
                    mapOf("1" to it, "2" to "InnoDB")
                })
                "information_schema.STATISTICS" in sql -> {
                    check("NON_UNIQUE=0" in sql && "TABLE_SCHEMA=DATABASE()" in sql)
                    result(rows.filter { it.unique }.map {
                        mapOf("TABLE_NAME" to it.table, "INDEX_NAME" to it.name, "COLUMN_NAME" to it.column,
                            "SEQ_IN_INDEX" to it.order, "SUB_PART" to it.prefixLength)
                    })
                }
                "WHERE 1=0" in sql -> result(emptyList())
                else -> error("Unexpected startup query")
            }
        }
        return EvmDurableCoordinator(source, WalletProperties().apply { operations.durableEvm = true })
    }

    private fun result(rows: List<Map<String, Any?>>): ResultSet {
        var position = -1
        val result = mock(ResultSet::class.java)
        `when`(result.next()).thenAnswer { ++position < rows.size }
        `when`(result.getString(org.mockito.ArgumentMatchers.anyInt())).thenAnswer {
            val column: Int = it.getArgument(0)
            rows[position][column.toString()] as String?
        }
        `when`(result.getString(org.mockito.ArgumentMatchers.anyString())).thenAnswer {
            rows[position][it.getArgument<String>(0)] as String?
        }
        `when`(result.getInt(org.mockito.ArgumentMatchers.anyString())).thenAnswer {
            rows[position][it.getArgument<String>(0)] as Int
        }
        `when`(result.getObject(org.mockito.ArgumentMatchers.anyString())).thenAnswer {
            rows[position][it.getArgument<String>(0)]
        }
        return result
    }

    private data class Index(
        val table: String, val name: String, val column: String, val order: Int,
        val prefixLength: Int? = null, val unique: Boolean = true
    )

    private val indexes =
        index("wallet_outbound_intent", "PRIMARY", "intent_id") +
            index("wallet_outbound_intent", "actor_scope", "actor_scope", "network_ref", "idempotency_key") +
            index("wallet_outbound_reservation", "PRIMARY", "network_ref", "resource_kind", "coordinate") +
            index("wallet_outbound_day_budget", "PRIMARY", "network_ref", "asset_ref", "budget_day") +
            index("wallet_outbound_day_hold", "PRIMARY", "intent_id") +
            index("wallet_outbound_evm_lane", "PRIMARY", "network_ref", "account_ref")

    private fun index(table: String, name: String, vararg columns: String): List<Index> =
        columns.mapIndexed { i, column -> Index(table, name, column, i + 1) }
}
