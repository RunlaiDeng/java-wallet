package com.wallet.test

import com.wallet.biz.utils.OperatorPasswords
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class OperatorPasswordsTest {
    @Test
    fun `new passwords verify without legacy salt and reject a different password`() {
        val password = "offline fixture only"
        val first = OperatorPasswords.encode(password)
        val second = OperatorPasswords.encode(password)
        assertThat(first).isNotEqualTo(second)
        assertThat(OperatorPasswords.isModern(first)).isTrue()
        assertThat(OperatorPasswords.matches(password, first, null)).isTrue()
        assertThat(OperatorPasswords.matches("wrong fixture", first, null)).isFalse()
    }
    @Test
    fun `only the exact historical empty-prefix verifier can migrate to a modern password`() {
        // Reference strings generated with the original project's official
        // Commons Codec 1.16.0 JAR, not the implementation being tested.
        val fixtures = listOf(
            Triple("synthetic test password", "fixtures", "fixtures\$olFhS0MgF/ausP6uw1uLD/"),
            Triple("中文fixtureé", "abc./123extra", "abc./123\$zRs1Miznn7JONv5ZlGYPC."),
            Triple("x", "a", "a\$991B0m/rM22TIwAFNrgYu/"),
            Triple("0123456789abcdefg", "test/123", "test/123\$zv0DOaAvcxf7STRvFQkFp1")
        )
        for ((password, salt, verifier) in fixtures) {
            assertThat(OperatorPasswords.isModern(verifier)).isFalse()
            assertThat(OperatorPasswords.matches(password, verifier, salt)).isTrue()
            assertThat(OperatorPasswords.matches(password + "x", verifier, salt)).isFalse()
            assertThat(OperatorPasswords.matches(password, verifier, "otherSalt")).isFalse()
            assertThat(OperatorPasswords.matches(password, verifier, null)).isFalse()
            assertThat(OperatorPasswords.matches(password, verifier + "A", salt)).isFalse()
        }
        assertThat(OperatorPasswords.matches("", fixtures[0].third, fixtures[0].second)).isFalse()
        assertThat(OperatorPasswords.matches("a".repeat(4097), fixtures[0].third, fixtures[0].second)).isFalse()
    }

}
