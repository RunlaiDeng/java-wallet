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
}
